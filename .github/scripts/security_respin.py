#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Checks of the automatic security respin's image inspection and advisory matching (035, R-REL-27 to R-REL-31, R-REL-33, R-REL-34).

It reads files that check-security-respin.sh produced, validates them and fails with a message on stderr and exit code 1
when anything is missing, duplicated or malformed, so that no problem can pass as "nothing changed". Python's standard library only.

  select-release RELEASES.json                       the highest stable version of paginated GitHub releases
  platforms INDEX.json                               "<index digest> <amd64 digest> <arm64 digest>" of an image index
  labels BASE_NAME amd64=CONFIG.json arm64=CONFIG.json   the base digest that both platform images of a release record
  inventory RPM_QUERY.tsv                            the normalized package inventory as JSON
  compare OLD.json NEW.json ARCHITECTURE             the packages added, removed and with a changed version, as JSON
  fixes CHANGES.json...                              the qualifying Red Hat security fixes among the changed packages, as JSON (queries the API)

The environment variable SECURITY_RESPIN_API replaces the API base only for a loopback address, for the tests.
"""
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

PLATFORMS = ("amd64", "arm64")
DIGEST = re.compile(r"^sha256:[0-9a-f]{64}$")
STABLE_TAG = re.compile(r"^v((?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*))$")
INDEX_TYPES = {"application/vnd.oci.image.index.v1+json", "application/vnd.docker.distribution.manifest.list.v2+json"}
BASE_NAME_LABEL = "org.opencontainers.image.base.name"
BASE_DIGEST_LABEL = "org.opencontainers.image.base.digest"
SIGNING_KEY = "gpg-pubkey"

API_BASE = "https://access.redhat.com/hydra/rest/securitydata"
RPM_ARCH = {"amd64": "x86_64", "arm64": "aarch64"}
QUALIFYING = ("moderate", "important", "critical")
SEVERITIES = ("low",) + QUALIFYING
HARDENED_CPE = "cpe:/a:redhat:hummingbird:"
HARDENED_NAME = "Red Hat Hardened Images"
SEARCH_BATCH, CVE_BATCH, PAGE_SIZE, MAX_PAGES = 20, 50, 100, 200
MAX_RESPONSE_BYTES = 16 * 1024 * 1024
ATTEMPTS, TIMEOUT_SECONDS = 3, 30
RHSA = re.compile(r"^RHSA-[0-9]{4}:[0-9]+$")
NON_SECURITY = re.compile(r"^RH(?:BA|EA)-[0-9]{4}:[0-9]+$")
CVE = re.compile(r"^CVE-[0-9]{4}-[0-9]{4,}$")
PACKAGE_NAME = re.compile(r"^[A-Za-z0-9._+-]+$")
EVR_PART = re.compile(r"^[A-Za-z0-9._+~^]+$")
PRODUCT_ID = re.compile(r"^(?P<name>[A-Za-z0-9._+-]+)-(?P<epoch>[0-9]+):(?P<vr>[A-Za-z0-9._+~^%-]+)@(?P<arch>[A-Za-z0-9_]+)(?:@(?P<repo>[A-Za-z0-9._-]+))?$")
PURL = re.compile(r"^pkg:rpm/redhat/(?P<name>[^@/?#]+)@(?P<vr>[^?#]+)\?(?P<qualifiers>[^#]+)$")
RPM_VERCMP = '%{lua: print(rpm.vercmp(os.getenv("SR_A"), os.getenv("SR_B")))}'


class CheckError(Exception):
    pass


def log(message):
    print(message, file=sys.stderr)


def load(path):
    try:
        with open(path, encoding="utf-8") as handle:
            return json.load(handle)
    except (OSError, ValueError) as error:
        raise CheckError(f"{path} cannot be read as JSON: {error}")


def select_release(pages):
    if not isinstance(pages, list) or not all(isinstance(page, list) for page in pages):
        raise CheckError("The release listing is not a list of pages.")
    best = None
    for page in pages:
        for release in page:
            if not isinstance(release, dict) or not isinstance(release.get("tag_name"), str) \
                    or not isinstance(release.get("draft"), bool) or not isinstance(release.get("prerelease"), bool):
                raise CheckError("The release listing has an entry without tag_name, draft or prerelease.")
            match = STABLE_TAG.match(release["tag_name"])
            if release["draft"] or release["prerelease"] or not match:
                continue
            version = match.group(1)
            key = tuple(int(part) for part in version.split("."))
            if best is None or key > best[0]:
                best = (key, version)
    if best is None:
        raise CheckError("There is no published stable release.")
    return best[1]


def platforms(index):
    if not isinstance(index, dict) or index.get("mediaType") not in INDEX_TYPES or not isinstance(index.get("manifests"), list):
        raise CheckError("The image is not an image index.")
    if not isinstance(index.get("digest"), str) or not DIGEST.match(index["digest"]):
        raise CheckError("The image index has no valid digest.")
    found = {arch: [] for arch in PLATFORMS}
    for manifest in index["manifests"]:
        platform = manifest.get("platform") if isinstance(manifest, dict) else None
        if not isinstance(platform, dict):
            raise CheckError("The image index has a manifest without a platform.")
        if platform.get("os") == "linux" and platform.get("architecture") in found:
            found[platform["architecture"]].append(manifest.get("digest"))
    for arch, digests in found.items():
        if len(digests) != 1:
            raise CheckError(f"The image index has {len(digests)} linux/{arch} manifests, expected exactly 1.")
        if not isinstance(digests[0], str) or not DIGEST.match(digests[0]):
            raise CheckError(f"The linux/{arch} manifest has no valid digest.")
    if found["amd64"][0] == found["arm64"][0]:
        raise CheckError("Both platforms use the same manifest digest.")
    return index["digest"], found["amd64"][0], found["arm64"][0]


def labels(expected_name, configs):
    digests = set()
    for arch, config in configs.items():
        if not isinstance(config, dict) or config.get("os") != "linux" or config.get("architecture") != arch:
            raise CheckError(f"The {arch} image configuration is not for linux/{arch}.")
        values = (config.get("config") or {}).get("Labels") if isinstance(config.get("config"), dict) else None
        if not isinstance(values, dict):
            raise CheckError(f"The {arch} image has no labels.")
        if values.get(BASE_NAME_LABEL) != expected_name:
            raise CheckError(f"The {arch} image's base name is {values.get(BASE_NAME_LABEL)!r}, expected {expected_name!r}.")
        digest = values.get(BASE_DIGEST_LABEL)
        if not isinstance(digest, str) or not DIGEST.match(digest):
            raise CheckError(f"The {arch} image's base digest label is missing or malformed.")
        digests.add(digest)
    if len(digests) != 1:
        raise CheckError("The platform images record different base digests.")
    return digests.pop()


def inventory(text):
    packages = {}
    for number, line in enumerate(text.splitlines(), 1):
        fields = line.split("\t")
        if len(fields) != 5 or not all(fields) or not re.fullmatch(r"[0-9]+", fields[1]):
            raise CheckError(f"Line {number} of the RPM query is malformed.")
        name, epoch, version, release, arch = fields
        if name == SIGNING_KEY:
            continue
        if (name, arch) in packages:
            raise CheckError(f"The package {name}.{arch} appears more than once.")
        packages[(name, arch)] = {"name": name, "arch": arch, "epoch": int(epoch), "version": version, "release": release}
    if not packages:
        raise CheckError("The RPM database has no ordinary packages.")
    return sorted(packages.values(), key=lambda p: (p["name"], p["arch"]))


def _index(packages, label):
    if not isinstance(packages, list):
        raise CheckError(f"The {label} inventory is not a list.")
    result = {}
    for package in packages:
        if not isinstance(package, dict) or not all(isinstance(package.get(k), str) for k in ("name", "arch", "version", "release")) \
                or not isinstance(package.get("epoch"), int):
            raise CheckError(f"The {label} inventory has a malformed package.")
        key = (package["name"], package["arch"])
        if key in result:
            raise CheckError(f"The {label} inventory repeats {key[0]}.{key[1]}.")
        result[key] = package
    if not result:
        raise CheckError(f"The {label} inventory is empty.")
    return result


def compare(old, new, architecture):
    old_index, new_index = _index(old, "old"), _index(new, "new")
    version = lambda p: (p["epoch"], p["version"], p["release"])
    return {
        "architecture": architecture,
        "changed": [{"name": k[0], "arch": k[1], "old": old_index[k], "new": new_index[k]}
                    for k in sorted(old_index.keys() & new_index.keys()) if version(old_index[k]) != version(new_index[k])],
        "added": [new_index[k] for k in sorted(new_index.keys() - old_index.keys())],
        "removed": [old_index[k] for k in sorted(old_index.keys() - new_index.keys())],
    }


_vercmp_cache = {}


def vercmp(a, b):
    """RPM's own segment comparison of two version or release strings; the values reach it as environment data, never as source."""
    for value in (a, b):
        if not isinstance(value, str) or not EVR_PART.match(value):
            raise CheckError(f"{value!r} is not a valid RPM version or release.")
    if (a, b) not in _vercmp_cache:
        try:
            result = subprocess.run(["rpm", "--eval", RPM_VERCMP], env={**os.environ, "SR_A": a, "SR_B": b},
                                    capture_output=True, text=True, timeout=30)
        except (OSError, subprocess.SubprocessError) as error:
            raise CheckError(f"RPM cannot compare versions: {error}")
        if result.returncode != 0 or result.stdout.strip() not in ("-1", "0", "1"):
            raise CheckError(f"RPM failed to compare {a!r} and {b!r}.")
        _vercmp_cache[(a, b)] = int(result.stdout.strip())
    return _vercmp_cache[(a, b)]


def evr_cmp(x, y):
    """Compares (epoch, version, release) tuples: epochs as numbers, then RPM's version and release ordering."""
    if x[0] != y[0]:
        return -1 if x[0] < y[0] else 1
    return vercmp(x[1], y[1]) or vercmp(x[2], y[2])


def evr_of(package):
    return (package["epoch"], package["version"], package["release"])


def evr_text(evr):
    return f"{evr[0]}:{evr[1]}-{evr[2]}"


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


class Api:
    """Reads JSON from the Red Hat security data API only: one fixed base, no redirects, bounded retries and response sizes."""

    def __init__(self, base=None, sleep=time.sleep):
        base = base or os.environ.get("SECURITY_RESPIN_API") or API_BASE
        parts = urllib.parse.urlsplit(base)
        if base != API_BASE and not (parts.scheme == "http" and parts.hostname in ("127.0.0.1", "localhost")):
            raise CheckError(f"The API base {base!r} is not the Red Hat security data API.")
        self.base = base.rstrip("/")
        self.sleep = sleep
        self.opener = urllib.request.build_opener(NoRedirect)

    def get(self, path, params=()):
        url = self.base + path + ("?" + urllib.parse.urlencode(params) if params else "")
        failure = None
        for attempt in range(ATTEMPTS):
            if attempt:
                self.sleep(2 ** attempt)
            try:
                request = urllib.request.Request(url, headers={"Accept": "application/json", "User-Agent": "switchyard-security-respin"})
                with self.opener.open(request, timeout=TIMEOUT_SECONDS) as response:
                    body = response.read(MAX_RESPONSE_BYTES + 1)
            except urllib.error.HTTPError as error:
                error.close()
                if error.code != 429 and error.code < 500:
                    raise CheckError(f"The API answered {error.code} for {path}.")
                failure = f"status {error.code}"
                continue
            except (urllib.error.URLError, OSError) as error:
                failure = str(error)
                continue
            if len(body) > MAX_RESPONSE_BYTES:
                raise CheckError(f"The API response for {path} is larger than {MAX_RESPONSE_BYTES} bytes.")
            try:
                return json.loads(body)
            except ValueError as error:
                raise CheckError(f"The API response for {path} is not JSON: {error}")
        raise CheckError(f"The API request for {path} failed {ATTEMPTS} times: {failure}")

    def pages(self, path, params):
        """Every item of a paginated list; the end is an empty page, and a list that does not end within MAX_PAGES fails."""
        items = []
        for page in range(1, MAX_PAGES + 1):
            batch = self.get(path, [*params, ("per_page", PAGE_SIZE), ("page", page)])
            if not isinstance(batch, list):
                raise CheckError(f"The API response for {path} page {page} is not a list.")
            if not batch:
                return items
            items.extend(batch)
        raise CheckError(f"The API list {path} did not end within {MAX_PAGES} pages.")


def _batches(values, size):
    values = sorted(values)
    return [values[i:i + size] for i in range(0, len(values), size)]


def search_advisories(api, names):
    """The ids of the security advisories (RHSA) in the search results for the given package names that list a hardened images package of one of them.

    The search result is only a pre-filter (DV-3): the hardened images' package lists give the epoch after a hyphen and the architecture after "@",
    the other products' lists do not. A change of that format can make the filter miss a fix. The search also returns bug fix and enhancement
    advisories (RHBA, RHEA), which are not security fixes; any other id, or a package list that is not a list of strings, fails."""
    found = set()
    for batch in _batches(names, SEARCH_BATCH):
        entries = api.pages("/csaf.json", [("package", ",".join(batch))])
        log(f"Advisory search for {', '.join(batch)}: {len(entries)} entries.")
        for entry in entries:
            if not isinstance(entry, dict) or not isinstance(entry.get("RHSA"), str) or not (RHSA.match(entry["RHSA"]) or NON_SECURITY.match(entry["RHSA"])):
                raise CheckError(f"An entry of the advisory search has no valid advisory id: {str(entry)[:80]!r}.")
            released = entry.get("released_packages")
            if not isinstance(released, list) or not all(isinstance(p, str) for p in released):
                raise CheckError(f"The search entry {entry['RHSA']} has no list of released packages.")
            if not RHSA.match(entry["RHSA"]):
                log(f"Discarded {entry['RHSA']}: not a security advisory.")
                continue
            for package in released:
                head, at, _ = package.partition("@")
                match = re.match(r"^(.+)-[0-9]+:[^:]+-[^:]+$", head)
                if at and match and match.group(1) in names:
                    found.add(entry["RHSA"])
                    break
            else:
                log(f"Discarded {entry['RHSA']}: search metadata has no changed package in the expected name-epoch:version-release@arch format.")
    log(f"Reading {len(found)} candidate RHSA document(s): {', '.join(sorted(found)) or 'none'}.")
    return sorted(found)


def _hardened_product_ids(branches, depth=0):
    """The ids of the hardened images products in a product tree; tolerant, because most advisories belong to other products."""
    found = set()
    if isinstance(branches, list) and depth <= 10:
        for branch in branches:
            if not isinstance(branch, dict):
                continue
            product = branch.get("product")
            helper = product.get("product_identification_helper") if isinstance(product, dict) else None
            if isinstance(helper, dict) and isinstance(product.get("product_id"), str) and str(helper.get("cpe", "")).startswith(HARDENED_CPE):
                found.add(product["product_id"])
            found |= _hardened_product_ids(branch.get("branches"), depth + 1)
    return found


def _walk(branches, products, depth=0):
    if not isinstance(branches, list) or depth > 10:
        raise CheckError("The product tree has malformed branches.")
    for branch in branches:
        if not isinstance(branch, dict):
            raise CheckError("The product tree has a malformed branch.")
        product = branch.get("product")
        if product is not None:
            if not isinstance(product, dict) or not isinstance(product.get("product_id"), str):
                raise CheckError("The product tree has a product without product_id.")
            if product["product_id"] in products:
                raise CheckError(f"The product tree repeats {product['product_id']!r}.")
            products[product["product_id"]] = product
        if "branches" in branch:
            _walk(branch["branches"], products, depth + 1)


def hardened_packages(doc, rhsa):
    """The hardened image packages of a CSAF advisory by their product id: binary packages as dicts of name, epoch, version, release, arch and repository, source packages as None.

    An advisory of another product yields none; a link that cannot be resolved to one of its RPM packages fails."""
    tracking = (doc.get("document") or {}).get("tracking") if isinstance(doc, dict) and isinstance(doc.get("document"), dict) else None
    if not isinstance(tracking, dict) or tracking.get("id") != rhsa:
        raise CheckError(f"The CSAF document is not the advisory {rhsa}.")
    tree = doc.get("product_tree")
    found = _hardened_product_ids(tree.get("branches")) if isinstance(tree, dict) else set()
    if not found:
        text = json.dumps(doc).lower()
        if "hummingbird" in text or HARDENED_NAME.lower() in text:
            raise CheckError(f"The advisory {rhsa} mentions Hummingbird but has no readable hardened images product.")
        return {}, set()
    if not isinstance(tree.get("relationships"), list):
        raise CheckError(f"The advisory {rhsa} has no product relationships.")
    products = {}
    _walk(tree.get("branches"), products)
    hardened = found
    packages = {}
    for relationship in tree["relationships"]:
        full = relationship.get("full_product_name") if isinstance(relationship, dict) else None
        if not isinstance(full, dict) or not isinstance(full.get("product_id"), str) or not isinstance(relationship.get("product_reference"), str) \
                or not isinstance(relationship.get("relates_to_product_reference"), str):
            raise CheckError(f"The advisory {rhsa} has a malformed product relationship.")
        if relationship["relates_to_product_reference"] not in hardened:
            continue
        if relationship.get("category") != "default_component_of":
            raise CheckError(f"The advisory {rhsa} relates {full['product_id']!r} to the hardened images in an unexpected way.")
        if full["product_id"] in packages:
            raise CheckError(f"The advisory {rhsa} repeats the product {full['product_id']!r}.")
        reference = relationship["product_reference"]
        helper = (products.get(reference) or {}).get("product_identification_helper")
        purl = helper.get("purl") if isinstance(helper, dict) else None
        if not isinstance(purl, str):
            raise CheckError(f"The advisory {rhsa} links {full['product_id']!r} to {reference!r}, which has no package URL.")
        packages[full["product_id"]] = _package(rhsa, reference, purl)
    return packages, hardened


def _package(rhsa, product_id, purl):
    match, pid = PURL.match(purl), PRODUCT_ID.match(product_id)
    if not match or not pid:
        raise CheckError(f"The advisory {rhsa} has a malformed package {product_id!r} or URL {purl!r}.")
    try:
        qualifiers = urllib.parse.parse_qs(match.group("qualifiers"), strict_parsing=True, errors="strict")
    except ValueError:
        raise CheckError(f"The package URL {purl!r} in {rhsa} has malformed qualifiers.")
    if any(len(v) != 1 for v in qualifiers.values()) or not qualifiers.get("arch") or not qualifiers.get("distro", [""])[0].startswith("hummingbird-"):
        raise CheckError(f"The package URL {purl!r} in {rhsa} is not a Hummingbird package with one architecture.")
    arch = qualifiers["arch"][0]
    name, vr = urllib.parse.unquote(match.group("name")), urllib.parse.unquote(match.group("vr"))
    id_vr = urllib.parse.unquote(pid.group("vr"))
    if name != pid.group("name") or vr != id_vr or arch != pid.group("arch") or not PACKAGE_NAME.match(name):
        raise CheckError(f"The package URL {purl!r} in {rhsa} does not match the product {product_id!r}.")
    if "epoch" in qualifiers and (not qualifiers["epoch"][0].isdigit() or int(qualifiers["epoch"][0]) != int(pid.group("epoch"))):
        raise CheckError(f"The package URL {purl!r} in {rhsa} has an epoch inconsistent with {product_id!r}.")
    if arch == "src":
        return None
    version, _, release = vr.rpartition("-")
    if not EVR_PART.match(version) or not EVR_PART.match(release):
        raise CheckError(f"The package URL {purl!r} in {rhsa} has a malformed version.")
    repository = (qualifiers.get("repository_id") or [None])[0]
    if pid.group("repo") is not None and pid.group("repo") != repository:
        raise CheckError(f"The package URL {purl!r} in {rhsa} names another repository than {product_id!r}.")
    return {"name": name, "epoch": int(pid.group("epoch")), "version": version, "release": release, "arch": arch, "repository": repository}


def advisory_fixes(doc, rhsa):
    """[(cve, hardened package)] for every CVE whose fixed products include a hardened image binary package of the advisory."""
    packages, hardened = hardened_packages(doc, rhsa)
    if not hardened:
        log(f"Discarded {rhsa}: its product tree has no Red Hat Hardened Images product.")
        return []
    vulnerabilities = doc.get("vulnerabilities")
    if not isinstance(vulnerabilities, list):
        raise CheckError(f"The advisory {rhsa} has no vulnerabilities list.")
    result = []
    for vulnerability in vulnerabilities:
        cve = vulnerability.get("cve") if isinstance(vulnerability, dict) else None
        status = vulnerability.get("product_status") if isinstance(vulnerability, dict) else None
        fixed = status.get("fixed", []) if isinstance(status, dict) else None
        if not isinstance(cve, str) or not CVE.match(cve) or not isinstance(fixed, list) or not all(isinstance(f, str) for f in fixed):
            raise CheckError(f"The advisory {rhsa} has a vulnerability without a valid CVE, product status or fixed list.")
        for product_id in fixed:
            if product_id in packages:
                if packages[product_id]:
                    result.append((cve, packages[product_id]))
            elif any(product_id.startswith(h + ":") for h in hardened):
                raise CheckError(f"The advisory {rhsa} lists the fixed product {product_id!r}, which is no package of the hardened images.")
    log(f"{rhsa}: {len(result)} CVE/binary-package fixed-product entries for Red Hat Hardened Images.")
    return result


def severities(api, cves):
    """Red Hat's own severity of each CVE; every requested CVE must be answered exactly once with a known severity."""
    result = {}
    for batch in _batches(cves, CVE_BATCH):
        for entry in api.pages("/cve.json", [("ids", ",".join(batch))]):
            cve = entry.get("CVE") if isinstance(entry, dict) else None
            severity = entry.get("severity") if isinstance(entry, dict) else None
            if cve not in batch or cve in result:
                raise CheckError(f"The CVE API answered an unrequested or repeated CVE: {cve!r}.")
            if not isinstance(severity, str) or severity.lower() not in SEVERITIES:
                raise CheckError(f"The CVE {cve} has no known Red Hat severity: {severity!r}.")
            result[cve] = severity.lower()
    missing = sorted(set(cves) - set(result))
    if missing:
        raise CheckError(f"The CVE API has no answer for {', '.join(missing)}.")
    return result


def _upgrades(changes):
    architecture = changes.get("architecture") if isinstance(changes, dict) else None
    if not isinstance(architecture, str) or architecture not in RPM_ARCH or not isinstance(changes.get("changed"), list):
        raise CheckError("The changes are not a package comparison of amd64 or arm64.")
    result = []
    for change in changes["changed"]:
        if not isinstance(change, dict) or not isinstance(change.get("old"), dict) or not isinstance(change.get("new"), dict):
            raise CheckError("The changes have a malformed entry.")
        old, new = change["old"], change["new"]
        for package in (old, new):
            if not all(isinstance(package.get(k), str) for k in ("name", "arch", "version", "release")) or not isinstance(package.get("epoch"), int) \
                    or isinstance(package["epoch"], bool) or not PACKAGE_NAME.match(package["name"]):
                raise CheckError("The changes have a malformed package.")
        if old["name"] != new["name"] or old["arch"] != new["arch"] or old["arch"] not in (RPM_ARCH[architecture], "noarch"):
            raise CheckError(f"The changed package {old['name']}.{old['arch']} does not belong to {architecture}.")
        result.append((old, new))
    return architecture, result


def find_fixes(all_changes, api):
    """The qualifying fixes among the changed packages of each platform, and the fixes ignored with their reason, from this run's data only."""
    platforms = [_upgrades(changes) for changes in all_changes]
    if len({architecture for architecture, _ in platforms}) != len(platforms):
        raise CheckError("A platform was given more than once.")
    names = {old["name"] for _, upgrades in platforms for old, _ in upgrades}
    if not names:
        log("No installed package versions changed; no advisory search is needed.")
        return {"fixes": [], "ignored": []}
    advisories = {rhsa: advisory_fixes(api.get(f"/csaf/{urllib.parse.quote(rhsa)}.json"), rhsa) for rhsa in search_advisories(api, names)}
    matches = []
    discarded = {}

    def discard(rhsa, reason):
        counts = discarded.setdefault(rhsa, {})
        counts[reason] = counts.get(reason, 0) + 1

    for architecture, upgrades in platforms:
        native = RPM_ARCH[architecture]
        for old, new in upgrades:
            if evr_cmp(evr_of(old), evr_of(new)) >= 0:
                log(f"Discarded change {old['name']}.{old['arch']} ({architecture}): {evr_text(evr_of(old))} -> {evr_text(evr_of(new))} is not an upgrade.")
                continue
            for rhsa, fixes in advisories.items():
                for cve, fixed in fixes:
                    if fixed["name"] != old["name"]:
                        continue
                    if fixed["arch"] != old["arch"]:
                        discard(rhsa, f"{old['name']} ({architecture}): fixed RPM architecture {fixed['arch']} does not match {old['arch']}")
                        continue
                    if fixed["arch"] == "noarch" and fixed["repository"] != f"public-hummingbird-{native}-rpms":
                        discard(rhsa, f"{old['name']} ({architecture}): noarch repository {fixed['repository']} does not match {native}")
                        continue
                    if evr_cmp(evr_of(old), evr_of(fixed)) < 0:
                        matches.append((architecture, old, new, fixed, rhsa, cve))
                    else:
                        discard(rhsa, f"{old['name']} ({architecture}): installed {evr_text(evr_of(old))} already reaches fixed {evr_text(evr_of(fixed))}")
    for rhsa, fixes in advisories.items():
        if fixes and not any(match[4] == rhsa for match in matches) and rhsa not in discarded:
            log(f"Discarded {rhsa}: no fixed binary package matches an upgraded installed package.")
    for rhsa, reasons in sorted(discarded.items()):
        for reason, count in sorted(reasons.items()):
            log(f"Excluded {rhsa} fixed-product entries: {reason} ({count} entries).")
    log(f"{len(matches)} matching fix candidate(s) before checking the base version and Red Hat severity.")
    levels = severities(api, sorted({m[5] for m in matches})) if matches else {}
    fixes, ignored = [], []
    for architecture, old, new, fixed, rhsa, cve in matches:
        record = {"package": old["name"], "architecture": architecture, "rpm_arch": old["arch"], "old": evr_text(evr_of(old)), "new": evr_text(evr_of(new)),
                  "fixed": evr_text(evr_of(fixed)), "advisory": rhsa, "cve": cve, "severity": levels[cve]}
        reason = "the base has not reached the fixed version" if evr_cmp(evr_of(new), evr_of(fixed)) < 0 \
            else None if levels[cve] in QUALIFYING else "the severity is Low"
        if reason:
            ignored.append({**record, "reason": reason})
        else:
            fixes.append(record)
    order = lambda r: (r["package"], r["architecture"], r["advisory"], r["cve"], r["fixed"])
    return {"fixes": sorted(fixes, key=order), "ignored": sorted(ignored, key=order)}


def main(argv):
    command, args = (argv[0], argv[1:]) if argv else ("", [])
    try:
        if command == "select-release" and len(args) == 1:
            print(select_release(load(args[0])))
        elif command == "platforms" and len(args) == 1:
            print(" ".join(platforms(load(args[0]))))
        elif command == "labels" and len(args) == 3:
            configs = {}
            for spec in args[1:]:
                arch, _, path = spec.partition("=")
                if arch not in PLATFORMS or not path or arch in configs:
                    raise CheckError(f"Invalid platform configuration {spec!r}.")
                configs[arch] = load(path)
            if set(configs) != set(PLATFORMS):
                raise CheckError("Both platform configurations are required.")
            print(labels(args[0], configs))
        elif command == "inventory" and len(args) == 1:
            try:
                with open(args[0], encoding="utf-8") as handle:
                    print(json.dumps(inventory(handle.read()), indent=1))
            except (OSError, UnicodeError) as error:
                raise CheckError(f"{args[0]} cannot be read: {error}")
        elif command == "compare" and len(args) == 3 and args[2] in PLATFORMS:
            result = compare(load(args[0]), load(args[1]), args[2])
            log(f"{args[2]} package comparison: {len(result['changed'])} changed, {len(result['added'])} added, {len(result['removed'])} removed.")
            for change in result["changed"]:
                log(f"Changed: {change['name']}.{change['arch']} ({args[2]}) {evr_text(evr_of(change['old']))} -> {evr_text(evr_of(change['new']))}")
            for kind in ("added", "removed"):
                for package in result[kind]:
                    log(f"{kind.capitalize()}: {package['name']}.{package['arch']} ({args[2]}) {evr_text(evr_of(package))}")
            print(json.dumps(result, indent=1))
        elif command == "fixes" and 1 <= len(args) <= 2:
            result = find_fixes([load(path) for path in args], Api())
            for fix in result["fixes"]:
                print(f"Fix: {fix['package']}.{fix['rpm_arch']} ({fix['architecture']}) {fix['old']} -> {fix['new']} (fixed in {fix['fixed']}), "
                      f"{fix['advisory']}, {fix['cve']}, {fix['severity']}", file=sys.stderr)
            for fix in result["ignored"]:
                print(f"Ignored: {fix['package']}.{fix['rpm_arch']} ({fix['architecture']}) {fix['old']} -> {fix['new']} (fixed in {fix['fixed']}), "
                      f"{fix['advisory']}, {fix['cve']}, {fix['severity']}: {fix['reason']}", file=sys.stderr)
            print(json.dumps(result, indent=1))
        else:
            print(__doc__, file=sys.stderr)
            return 2
    except CheckError as error:
        print(error, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
