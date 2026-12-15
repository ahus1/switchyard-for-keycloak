#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Pure checks of the automatic security respin's image inspection (035, R-REL-27 to R-REL-29, R-REL-33).

It reads files that check-security-respin.sh produced, validates them and fails with a message on stderr and exit code 1
when anything is missing, duplicated or malformed, so that no problem can pass as "nothing changed". Python's standard library only.

  select-release RELEASES.json                       the highest stable version of paginated GitHub releases
  platforms INDEX.json                               "<index digest> <amd64 digest> <arm64 digest>" of an image index
  labels BASE_NAME amd64=CONFIG.json arm64=CONFIG.json   the base digest that both platform images of a release record
  inventory RPM_QUERY.tsv                            the normalized package inventory as JSON
  compare OLD.json NEW.json ARCHITECTURE             the packages added, removed and with a changed version, as JSON
"""
import json
import re
import sys

PLATFORMS = ("amd64", "arm64")
DIGEST = re.compile(r"^sha256:[0-9a-f]{64}$")
STABLE_TAG = re.compile(r"^v((?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*))$")
INDEX_TYPES = {"application/vnd.oci.image.index.v1+json", "application/vnd.docker.distribution.manifest.list.v2+json"}
BASE_NAME_LABEL = "org.opencontainers.image.base.name"
BASE_DIGEST_LABEL = "org.opencontainers.image.base.digest"
SIGNING_KEY = "gpg-pubkey"


class CheckError(Exception):
    pass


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
            print(json.dumps(compare(load(args[0]), load(args[1]), args[2]), indent=1))
        else:
            print(__doc__, file=sys.stderr)
            return 2
    except CheckError as error:
        print(error, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
