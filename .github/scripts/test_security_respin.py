#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Unit tests of security_respin.py (035, R-REL-27 to R-REL-31, R-REL-33, R-REL-34). Usage: test_security_respin.py

The version comparison tests use the real rpm; they are skipped without it unless CI is set."""
import copy
import contextlib
import http.server
import io
import json
import os
import shutil
import sys
import threading
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import security_respin as sr  # noqa: E402

D = lambda c: "sha256:" + c * 64


def release(tag, draft=False, pre=False):
    return {"tag_name": tag, "draft": draft, "prerelease": pre}


def index(manifests, digest=D("a"), media="application/vnd.oci.image.index.v1+json"):
    return {"mediaType": media, "digest": digest, "manifests": manifests}


def manifest(arch, digest, os_="linux"):
    return {"digest": digest, "platform": {"os": os_, "architecture": arch}}


def config(arch, name="base:1", digest=D("b")):
    return {"os": "linux", "architecture": arch,
            "config": {"Labels": {sr.BASE_NAME_LABEL: name, sr.BASE_DIGEST_LABEL: digest}}}


def pkg(name, version="1", release_="1", arch="x86_64", epoch=0):
    return {"name": name, "arch": arch, "epoch": epoch, "version": version, "release": release_}


class SelectRelease(unittest.TestCase):
    def test_highest_numeric_stable(self):
        releases = [release("v0.9.0"), release("v0.10.0"), release("v2.0.0", draft=True), release("v3.0.0-rc1", pre=True), release("nightly", pre=True), release("v1.0.0")]
        self.assertEqual("1.0.0", sr.select_release([releases[:3], releases[3:]]))

    def test_failures(self):
        for bad in ([], [[release("v1.0.0", pre=True)]], [[release("latest")]], "x", [[{"tag_name": "v1.0.0"}]], [release("v1.0.0")]):
            with self.subTest(bad=str(bad)[:40]), self.assertRaises(sr.CheckError):
                sr.select_release(bad)


class Platforms(unittest.TestCase):
    def test_pins_both(self):
        self.assertEqual((D("a"), D("1"), D("2")), sr.platforms(index([manifest("amd64", D("1")), manifest("arm64", D("2")), manifest("unknown", D("3"), "unknown")])))

    def test_failures(self):
        good = [manifest("amd64", D("1")), manifest("arm64", D("2"))]
        for name, bad in {
            "missing": index(good[:1]), "duplicate": index(good + [manifest("arm64", D("3"))]), "same digest": index([good[0], manifest("arm64", D("1"))]),
            "not an index": index(good, media="application/vnd.oci.image.manifest.v1+json"), "no digest": index(good, digest="latest"),
            "bad manifest digest": index([good[0], manifest("arm64", "sha256:xyz")]), "no platform": index(good + [{"digest": D("4")}]),
            "not a dict": [],
        }.items():
            with self.subTest(name), self.assertRaises(sr.CheckError):
                sr.platforms(bad)


class Labels(unittest.TestCase):
    def test_consistent(self):
        self.assertEqual(D("b"), sr.labels("base:1", {"amd64": config("amd64"), "arm64": config("arm64")}))

    def test_failures(self):
        ok = {"amd64": config("amd64"), "arm64": config("arm64")}
        no_labels = {"os": "linux", "architecture": "arm64", "config": {}}
        for name, bad in {
            "other name": {**ok, "arm64": config("arm64", name="other")}, "split digests": {**ok, "arm64": config("arm64", digest=D("c"))},
            "malformed digest": {**ok, "arm64": config("arm64", digest="sha256:x")}, "no labels": {**ok, "arm64": no_labels},
            "wrong architecture": {**ok, "arm64": config("amd64")},
        }.items():
            with self.subTest(name), self.assertRaises(sr.CheckError):
                sr.labels("base:1", bad)


class Inventory(unittest.TestCase):
    def test_normalizes_and_drops_signing_keys(self):
        result = sr.inventory("pam-libs\t0\t1.7.2\t4.1.hum1\tx86_64\ngpg-pubkey\t0\tabc\t1\t(none)\nglibc\t2\t2.39\t1\tx86_64\n")
        self.assertEqual(["glibc", "pam-libs"], [p["name"] for p in result])
        self.assertEqual(2, result[0]["epoch"])

    def test_failures(self):
        for name, bad in {"empty": "", "only keys": "gpg-pubkey\t0\ta\t1\tx86_64\n", "fields": "a\t0\t1\t1\n", "epoch": "a\t(none)\t1\t1\tx86_64\n",
                          "empty field": "a\t0\t\t1\tx86_64\n", "duplicate": "a\t0\t1\t1\tx86_64\na\t0\t2\t1\tx86_64\n"}.items():
            with self.subTest(name), self.assertRaises(sr.CheckError):
                sr.inventory(bad)

    def test_same_name_other_architecture_is_not_a_duplicate(self):
        self.assertEqual(2, len(sr.inventory("a\t0\t1\t1\tx86_64\na\t0\t1\t1\ti686\n")))


class Compare(unittest.TestCase):
    def test_identical(self):
        result = sr.compare([pkg("a")], [pkg("a")], "amd64")
        self.assertEqual(([], [], []), (result["changed"], result["added"], result["removed"]))

    def test_changes_additions_removals_and_noarch(self):
        old = [pkg("a"), pkg("b", epoch=0), pkg("gone"), pkg("tz", arch="noarch", version="1")]
        new = [pkg("a", release_="2"), pkg("b", epoch=1), pkg("fresh"), pkg("tz", arch="noarch", version="2")]
        result = sr.compare(old, new, "arm64")
        self.assertEqual(["a", "b", "tz"], [c["name"] for c in result["changed"]])
        self.assertEqual("noarch", result["changed"][2]["arch"])
        self.assertEqual(["fresh"], [p["name"] for p in result["added"]])
        self.assertEqual(["gone"], [p["name"] for p in result["removed"]])

    def test_failures(self):
        for name, args in {"empty": ([], [pkg("a")]), "duplicate": ([pkg("a"), pkg("a")], [pkg("a")]), "malformed": ([{"name": "a"}], [pkg("a")]),
                           "not a list": ({}, [pkg("a")])}.items():
            with self.subTest(name), self.assertRaises(sr.CheckError):
                sr.compare(*args, "amd64")


TESTDATA = os.path.join(os.path.dirname(os.path.abspath(__file__)), "security-respin-testdata")
HI = "Red Hat Hardened Images"
ARCHES = {"x86_64": "amd64", "aarch64": "arm64"}


def testdata(name):
    with open(os.path.join(TESTDATA, name), encoding="utf-8") as handle:
        return json.load(handle)


def product(pid, purl=None, cpe=None):
    helper = {"purl": purl} if purl else {"cpe": cpe}
    return {"category": "product_version" if purl else "product_name", "name": pid, "product": {"product_id": pid, "name": pid, "product_identification_helper": helper}}


def csaf(rhsa, packages, vulnerabilities, hardened=True):
    """packages: (name, epoch, version, release, arch); a noarch package is listed once per architecture's repository as in the real documents."""
    branches, relationships, ids = [], [], {}
    if hardened:
        branches.append({"category": "vendor", "name": "Red Hat", "branches": [{"category": "product_family", "name": HI, "branches": [product(HI, cpe="cpe:/a:redhat:hummingbird:1")]}]})
    for name, epoch, version, release, arch in packages:
        repos = [f"public-hummingbird-{a}-rpms" for a in ("x86_64", "aarch64")] if arch == "noarch" else [f"public-hummingbird-{arch}-rpms"]
        for repo in repos:
            pid = f"{name}-{epoch}:{version}-{release}@{arch}" + ("@" + repo if arch == "noarch" else "")
            purl = f"pkg:rpm/redhat/{name}@{version}-{release}?arch={arch}&distro=hummingbird-20251124&repository_id={repo}"
            branches.append({"category": "architecture", "name": arch, "branches": [product(pid, purl)]})
            relationships.append({"category": "default_component_of", "full_product_name": {"product_id": f"{HI}:{pid}", "name": pid},
                                  "product_reference": pid, "relates_to_product_reference": HI})
            ids.setdefault((name, arch, version, release), []).append(f"{HI}:{pid}")
    fixed = lambda names: [i for key, v in ids.items() if key[0] in names for i in v]
    return {"document": {"tracking": {"id": rhsa}}, "product_tree": {"branches": branches, "relationships": relationships},
            "vulnerabilities": [{"cve": cve, "product_status": {"fixed": fixed(names)}} for cve, names in vulnerabilities]}


def rhel_csaf(rhsa):
    """The schema of other products: no hardened images product, repeated product ids, other relationship categories and fixed product ids."""
    leaf = {"category": "product_version", "name": "pam-libs", "product": {"product_id": "pam-libs-0:1.6.1-8.el10_0.1.x86_64", "name": "pam-libs",
            "product_identification_helper": {"purl": "pkg:rpm/redhat/pam-libs@1.6.1-8.el10_0.1?arch=x86_64"}}}
    return {"document": {"tracking": {"id": rhsa}}, "vulnerabilities": [{"cve": "CVE-2026-5001", "product_status": {"fixed": ["AppStream-10.0:pam-libs-0:1.6.1-8.el10_0.1.x86_64"], "known_affected": ["x"]}},
                                                                          {"cve": "CVE-2026-5002"}],
            "product_tree": {"branches": [{"category": "vendor", "name": "Red Hat", "branches": [{"category": "architecture", "name": "x86_64", "branches": [leaf, leaf, {"category": "x"}]}]}],
                             "relationships": [{"category": "default_component_of", "full_product_name": {"product_id": "AppStream-10.0:pam-libs-0:1.6.1-8.el10_0.1.x86_64"},
                                                "product_reference": "pam-libs-0:1.6.1-8.el10_0.1.x86_64", "relates_to_product_reference": "AppStream-10.0"}, {"category": "other"}]}}


def entry(rhsa, packages):
    return {"RHSA": rhsa, "released_packages": [f"{n}-{e}:{v}-{r}@{a}" for n, e, v, r, a in packages]}


def changes(arch, *pairs):
    return {"architecture": arch, "added": [], "removed": [],
            "changed": [{"name": o["name"], "arch": o["arch"], "old": o, "new": n} for o, n in pairs]}


class FakeApi(sr.Api):
    """Answers from dictionaries and counts the requests; the pagination, batching and validation are the real ones."""

    def __init__(self, search=(), docs=None, cves=None):
        self.search, self.docs, self.cves, self.calls = list(search), docs or {}, cves or {}, []

    def get(self, path, params=()):
        params = dict(params)
        self.calls.append((path, params))
        page, size = int(params.get("page", 1)), int(params.get("per_page", sr.PAGE_SIZE))
        if path == "/csaf.json":
            items = self.search
        elif path == "/cve.json":
            items = [{"CVE": c, "severity": self.cves[c]} for c in params["ids"].split(",") if c in self.cves]
        elif path.startswith("/csaf/"):
            rhsa = path[len("/csaf/"):-len(".json")].replace("%3A", ":")
            if rhsa not in self.docs:
                raise sr.CheckError("The API answered 404.")
            return copy.deepcopy(self.docs[rhsa])
        else:
            raise AssertionError(path)
        return items[(page - 1) * size:page * size]


A = lambda name, version, release, arch="x86_64", epoch=0: pkg(name, version, release, arch, epoch)


def scenario(old, new, fixed, severity="important", arch="x86_64", extra_docs=None, rhsa="RHSA-2026:1", cve="CVE-2026-1001"):
    """One package changed from old to new while an advisory fixed it in `fixed` ((epoch, version, release))."""
    fixed_pkg = (old["name"], fixed[0], fixed[1], fixed[2], old["arch"])
    api = FakeApi([entry(rhsa, [fixed_pkg])], {rhsa: csaf(rhsa, [fixed_pkg], [(cve, [old["name"]])]), **(extra_docs or {})}, {cve: severity})
    return sr.find_fixes([changes(ARCHES[arch], (old, new))], api), api


class RealRpm(unittest.TestCase):
    @unittest.skipUnless(shutil.which("rpm") or os.environ.get("CI"), "rpm is not installed")
    def test_orders_like_rpm(self):
        for a, b, expected in [("1.10", "1.9", 1), ("1.9", "1.10", -1), ("1.0~rc1", "1.0", -1), ("1.0^git1", "1.0", 1), ("1.0^git1", "1.0.1", -1), ("1.0", "1.0", 0),
                               ("1.0~rc1", "1.0~rc2", -1), ("4.1.hum1", "4.2.hum1", -1), ("4.10.hum1", "4.9.hum1", 1), ("1.0a", "1.0", 1), ("8.el10_0.1", "8.el10_0.1", 0)]:
            with self.subTest(a=a, b=b):
                self.assertEqual(expected, sr.vercmp(a, b))
        self.assertEqual(1, sr.evr_cmp((1, "1.0", "1"), (0, "999", "99")))
        self.assertEqual(-1, sr.evr_cmp((2, "1.0", "1"), (10, "1.0", "1")))
        self.assertEqual(-1, sr.evr_cmp((0, "1.0", "1"), (0, "1.0", "2")))

    @unittest.skipUnless(shutil.which("rpm") or os.environ.get("CI"), "rpm is not installed")
    def test_values_are_data_and_malformed_values_fail(self):
        for bad in ["", "1 2", "1%{lua:os.exit(3)}", "1\"; os.exit(3) --", "$(id)", "1\n2", "1-2"]:
            with self.subTest(bad=bad), self.assertRaises(sr.CheckError):
                sr.vercmp(bad, "1")


class Fixes(unittest.TestCase):
    def test_pam_libs_real_advisory_on_both_architectures_and_noarch(self):
        doc, search, cves = testdata("RHSA-2026_105294.csaf.json"), testdata("search-pam-libs.json"), testdata("cve-137898.json")
        severity = {c["CVE"]: c["severity"] for c in cves}
        results = []
        for _ in range(2):
            api = FakeApi(search, {"RHSA-2026:105294": doc}, severity)
            platforms = [changes(arch, (A("pam-libs", "1.7.2", "4.1.hum1", native), A("pam-libs", "1.7.2", "4.2.hum1", native)),
                                 (A("pam-doc", "1.7.2", "4.1.hum1", "noarch"), A("pam-doc", "1.7.2", "4.2.hum1", "noarch")))
                         for native, arch in ARCHES.items()]
            results.append(sr.find_fixes(platforms, api))
        self.assertEqual(results[0], results[1])
        self.assertEqual([("pam-doc", "amd64", "noarch"), ("pam-doc", "arm64", "noarch"), ("pam-libs", "amd64", "x86_64"), ("pam-libs", "arm64", "aarch64")],
                         [(f["package"], f["architecture"], f["rpm_arch"]) for f in results[0]["fixes"]])
        fix = results[0]["fixes"][2]
        self.assertEqual(("0:1.7.2-4.1.hum1", "0:1.7.2-4.2.hum1", "RHSA-2026:105294", "CVE-2026-137898", "important"),
                         (fix["old"], fix["new"], fix["advisory"], fix["cve"], fix["severity"]))
        self.assertEqual([], results[0]["ignored"])

    def test_severities(self):
        old, new = A("p", "1", "1"), A("p", "1", "2")
        for severity, qualifies in {"low": False, "moderate": True, "important": True, "critical": True, "Important": True}.items():
            with self.subTest(severity):
                result, _ = scenario(old, new, (0, "1", "2"), severity)
                self.assertEqual(qualifies, bool(result["fixes"]))
                self.assertEqual(not qualifies, bool(result["ignored"]))

    def test_fixed_version_boundaries(self):
        old, new = A("p", "1.0", "1"), A("p", "1.0", "3")
        for name, fixed in {"fixed in the new version": (0, "1.0", "3"), "fixed between": (0, "1.0", "2"), "fixed in the old version": (0, "1.0", "1"),
                                      "fixed before the old": (0, "0.9", "9"), "not reached": (0, "1.0", "4"), "higher epoch not reached": (1, "0.1", "1")}.items():
            with self.subTest(name):
                result, _ = scenario(old, new, fixed)
                self.assertEqual(name in ("fixed in the new version", "fixed between"), bool(result["fixes"]))
                self.assertEqual(name in ("not reached", "higher epoch not reached"), bool(result["ignored"]))

    def test_epoch_change_counts_as_update(self):
        result, _ = scenario(A("p", "2", "1"), A("p", "1", "1", epoch=1), (1, "1", "1"))
        self.assertEqual(1, len(result["fixes"]))

    def test_purl_epoch_must_match_product_id(self):
        purl = "pkg:rpm/redhat/p@1-2?arch=x86_64&distro=hummingbird-1&epoch="
        self.assertEqual(2, sr._package("RHSA-2026:1", "p-2:1-2@x86_64", purl + "2")["epoch"])
        with self.assertRaises(sr.CheckError):
            sr._package("RHSA-2026:1", "p-2:1-2@x86_64", purl + "1")

    def test_unrelated_packages_architectures_and_products(self):
        old, new = A("pam-libs", "1", "1"), A("pam-libs", "1", "2")
        fixed = ("pam-libs", 0, "1", "2", "x86_64")
        arm_doc = csaf("RHSA-2026:1", [("pam-libs", 0, "1", "2", "aarch64")], [("CVE-2026-1001", ["pam-libs"])])
        api = FakeApi([entry("RHSA-2026:1", [("pam-libs", 0, "1", "2", "aarch64")])], {"RHSA-2026:1": arm_doc}, {"CVE-2026-1001": "critical"})
        output = io.StringIO()
        with contextlib.redirect_stderr(output):
            self.assertEqual([], sr.find_fixes([changes("amd64", (old, new))], api)["fixes"])
        self.assertIn("fixed RPM architecture aarch64 does not match x86_64", output.getvalue())
        no_product = csaf("RHSA-2026:3", [], [("CVE-2026-1002", [])], hardened=False)
        api = FakeApi([entry("RHSA-2026:3", [fixed])], {"RHSA-2026:3": no_product}, {})
        output = io.StringIO()
        with contextlib.redirect_stderr(output):
            self.assertEqual([], sr.find_fixes([changes("amd64", (old, new))], api)["fixes"])
        self.assertIn("RHSA-2026:3: its product tree has no Red Hat Hardened Images product", output.getvalue())
        prefix = FakeApi([entry("RHSA-2026:4", [("pam-libs", 0, "1", "2", "x86_64")])], {"RHSA-2026:4": csaf("RHSA-2026:4", [("pam-libs", 0, "1", "2", "x86_64")], [("CVE-2026-1004", ["pam-libs"])])}, {"CVE-2026-1004": "critical"})
        self.assertEqual([], sr.find_fixes([changes("amd64", (A("pam", "1", "1"), A("pam", "1", "2")))], prefix)["fixes"])

    def test_search_results_are_pre_filtered_by_the_hardened_package_list_format(self):
        f = ("p", 0, "1", "2", "x86_64")
        doc = csaf("RHSA-2026:1", [f], [("CVE-2026-1001", ["p"])])
        lists = {"RHSA-2026:1": ["p-0:1-2@x86_64", "p-0:1-2@src"], "RHSA-2026:2": ["p-0:1-2.x86_64"], "RHSA-2026:3": ["other-0:1-2@x86_64"],
                 "RHSA-2026:4": ["p-extra-0:1-2@x86_64"], "RHSA-2026:5": ["p-1-2@x86_64"], "RHSA-2026:6": ["p-doc-0:1-2@noarch@public-hummingbird-x86_64-rpms"], "RHSA-2026:7": []}
        docs = {r: doc for r in lists}
        docs["RHSA-2026:6"] = csaf("RHSA-2026:6", [("p-doc", 0, "1", "2", "noarch")], [("CVE-2026-1006", ["p-doc"])])
        api = FakeApi([{"RHSA": r, "released_packages": v} for r, v in lists.items()], docs, {"CVE-2026-1001": "low", "CVE-2026-1006": "moderate"})
        output = io.StringIO()
        with contextlib.redirect_stderr(output):
            result = sr.find_fixes([changes("amd64", (A("p", "1", "1"), A("p", "1", "2")), (A("p-doc", "1", "1", "noarch"), A("p-doc", "1", "2", "noarch")))], api)
        self.assertIn("RHSA-2026:2: search metadata has no changed package in the expected", output.getvalue())
        self.assertIn("Reading 2 candidate RHSA document(s): RHSA-2026:1, RHSA-2026:6", output.getvalue())
        self.assertEqual(["/csaf/RHSA-2026%3A1.json", "/csaf/RHSA-2026%3A6.json"], [c[0] for c in api.calls if c[0].startswith("/csaf/")])
        self.assertEqual(["p-doc"], [x["package"] for x in result["fixes"]])
        self.assertEqual(["p"], [x["package"] for x in result["ignored"]])

    def test_malformed_search_package_lists_fail(self):
        for name, released in {"missing": None, "not a list": "p-0:1-2@x86_64", "not strings": ["p-0:1-2@x86_64", 7], "null": [None]}.items():
            search = [{"RHSA": "RHSA-2026:1"}] if released is None else [{"RHSA": "RHSA-2026:1", "released_packages": released}]
            with self.subTest(name), self.assertRaises(sr.CheckError):
                sr.find_fixes([changes("amd64", (A("p", "1", "1"), A("p", "1", "2")))], FakeApi(search, {}, {}))

    def test_other_products_advisory_schema_is_tolerated(self):
        api = FakeApi([entry("RHSA-2026:2", [("p", 0, "1", "2", "x86_64")])], {"RHSA-2026:2": rhel_csaf("RHSA-2026:2")}, {})
        self.assertEqual({"fixes": [], "ignored": []}, sr.find_fixes([changes("amd64", (A("p", "1", "1"), A("p", "1", "2")))], api))

    def test_bug_fix_advisories_are_not_security_fixes(self):
        f = ("p", 0, "1", "2", "x86_64")
        api = FakeApi([entry("RHBA-2026:7", [f]), entry("RHEA-2026:8", [f])], {}, {})
        self.assertEqual({"fixes": [], "ignored": []}, sr.find_fixes([changes("amd64", (A("p", "1", "1"), A("p", "1", "2")))], api))
        self.assertEqual({"/csaf.json"}, {c[0] for c in api.calls})

    def test_each_candidate_is_read_in_full_once_and_a_failed_read_fails(self):
        old, new = A("p", "1", "1"), A("p", "1", "2")
        f = ("p", 0, "1", "2", "x86_64")
        entries = [entry(f"RHSA-2026:{i}", [f]) for i in (1, 2, 3)]
        docs = {"RHSA-2026:1": csaf("RHSA-2026:1", [f], [("CVE-2026-1001", ["p"])]), "RHSA-2026:2": rhel_csaf("RHSA-2026:2"), "RHSA-2026:3": rhel_csaf("RHSA-2026:3")}
        api = FakeApi(entries, docs, {"CVE-2026-1001": "moderate"})
        result = sr.find_fixes([changes("amd64", (old, new)), changes("arm64", (A("p", "1", "1", "aarch64"), A("p", "1", "2", "aarch64")))], api)
        self.assertEqual(["amd64"], [x["architecture"] for x in result["fixes"]])
        fetched = [c[0] for c in api.calls if c[0].startswith("/csaf/")]
        self.assertEqual(["/csaf/RHSA-2026%3A1.json", "/csaf/RHSA-2026%3A2.json", "/csaf/RHSA-2026%3A3.json"], fetched)
        docs.pop("RHSA-2026:3")
        with self.assertRaises(sr.CheckError):
            sr.find_fixes([changes("amd64", (old, new))], FakeApi(entries, docs, {"CVE-2026-1001": "moderate"}))

    def test_source_packages_are_not_fixes(self):
        doc = csaf("RHSA-2026:1", [("p", 0, "1", "2", "src")], [("CVE-2026-1001", ["p"])])
        api = FakeApi([entry("RHSA-2026:1", [("p", 0, "1", "2", "src")])], {"RHSA-2026:1": doc}, {})
        self.assertEqual([], sr.find_fixes([changes("amd64", (A("p", "1", "1"), A("p", "1", "2")))], api)["fixes"])

    def test_no_update_means_no_requests(self):
        api = FakeApi()
        same = sr.compare([pkg("p")], [pkg("p")], "amd64")
        self.assertEqual({"fixes": [], "ignored": []}, sr.find_fixes([same], api))
        self.assertEqual([], api.calls)
        downgrade = changes("amd64", (A("p", "1", "2"), A("p", "1", "1")))
        self.assertEqual({"fixes": [], "ignored": []}, sr.find_fixes([downgrade], api))
        self.assertEqual("/csaf.json", api.calls[0][0])
        self.assertEqual("p", api.calls[0][1]["package"])

    def test_non_security_update_without_advisory(self):
        api = FakeApi([], {}, {})
        self.assertEqual({"fixes": [], "ignored": []}, sr.find_fixes([changes("amd64", (A("p", "1", "1"), A("p", "1", "2")))], api))

    def test_batches_and_pages(self):
        original = sr.PAGE_SIZE, sr.SEARCH_BATCH, sr.CVE_BATCH
        sr.PAGE_SIZE, sr.SEARCH_BATCH, sr.CVE_BATCH = 2, 2, 2
        try:
            names = ["a", "b", "c"]
            fixed = [(n, 0, "1", "2", "x86_64") for n in names]
            docs = {f"RHSA-2026:{i}": csaf(f"RHSA-2026:{i}", [fixed[i]], [(f"CVE-2026-100{i}", [names[i]])]) for i in range(3)}
            api = FakeApi([entry(f"RHSA-2026:{i}", [fixed[i]]) for i in range(3)], docs, {f"CVE-2026-100{i}": "moderate" for i in range(3)})
            result = sr.find_fixes([changes("amd64", *[(A(n, "1", "1"), A(n, "1", "2")) for n in names])], api)
            self.assertEqual(names, [f["package"] for f in result["fixes"]])
            searches = [c[1] for c in api.calls if c[0] == "/csaf.json"]
            self.assertEqual([("a,b", 1), ("a,b", 2), ("a,b", 3), ("c", 1), ("c", 2), ("c", 3)], [(s["package"], s["page"]) for s in searches])
        finally:
            sr.PAGE_SIZE, sr.SEARCH_BATCH, sr.CVE_BATCH = original

    def test_pagination_that_does_not_end_fails(self):
        class Endless(FakeApi):
            def get(self, path, params=()):
                return [{"x": 1}]
        original = sr.MAX_PAGES
        sr.MAX_PAGES = 3
        try:
            with self.assertRaises(sr.CheckError):
                Endless().pages("/csaf.json", [])
        finally:
            sr.MAX_PAGES = original

    def test_required_data_failures(self):
        old, new, f = A("p", "1", "1"), A("p", "1", "2"), ("p", 0, "1", "2", "x86_64")
        good = csaf("RHSA-2026:1", [f], [("CVE-2026-1001", ["p"])])

        def mutate(change):
            doc = copy.deepcopy(good)
            change(doc)
            return doc
        bad_docs = {
            "unknown reference": mutate(lambda d: d["product_tree"]["relationships"][0].update(product_reference="ghost")),
            "no purl": mutate(lambda d: d["product_tree"]["branches"][1]["branches"][0]["product"].pop("product_identification_helper")),
            "purl names another package": mutate(lambda d: d["product_tree"]["branches"][1]["branches"][0]["product"]["product_identification_helper"].update(
                purl="pkg:rpm/redhat/q@1-2?arch=x86_64&distro=hummingbird-1&repository_id=public-hummingbird-x86_64-rpms")),
            "purl other version": mutate(lambda d: d["product_tree"]["branches"][1]["branches"][0]["product"]["product_identification_helper"].update(
                purl="pkg:rpm/redhat/p@1-9?arch=x86_64&distro=hummingbird-1&repository_id=public-hummingbird-x86_64-rpms")),
            "purl not hummingbird": mutate(lambda d: d["product_tree"]["branches"][1]["branches"][0]["product"]["product_identification_helper"].update(
                purl="pkg:rpm/redhat/p@1-2?arch=x86_64&distro=rhel-10&repository_id=public-hummingbird-x86_64-rpms")),
            "malformed relationship": mutate(lambda d: d["product_tree"]["relationships"].append({"category": "default_component_of"})),
            "unexpected relationship category": mutate(lambda d: d["product_tree"]["relationships"][0].update(category="optional_component_of")),
            "unresolvable fixed product": mutate(lambda d: d["vulnerabilities"][0]["product_status"]["fixed"].append(f"{HI}:ghost-0:1-1@x86_64")),
            "fixed not a list": mutate(lambda d: d["vulnerabilities"][0]["product_status"].update(fixed="x")),
            "missing CVE": mutate(lambda d: d["vulnerabilities"][0].pop("cve")),
            "malformed CVE": mutate(lambda d: d["vulnerabilities"][0].update(cve="not-a-cve")),
            "other advisory": mutate(lambda d: d["document"]["tracking"].update(id="RHSA-2026:9")),
            "no vulnerabilities": mutate(lambda d: d.pop("vulnerabilities")),
            "no product tree": mutate(lambda d: d.pop("product_tree")),
            "repeated product": mutate(lambda d: d["product_tree"]["relationships"].append(copy.deepcopy(d["product_tree"]["relationships"][0]))),
            "not a document": [],
        }
        for name, doc in bad_docs.items():
            with self.subTest(name), self.assertRaises(sr.CheckError):
                sr.find_fixes([changes("amd64", (old, new))], FakeApi([entry("RHSA-2026:1", [f])], {"RHSA-2026:1": doc}, {"CVE-2026-1001": "high"}))
        for name, cves in {"missing CVE answer": {}, "no severity": {"CVE-2026-1001": None}, "unknown severity": {"CVE-2026-1001": "high"}}.items():
            with self.subTest(name), self.assertRaises(sr.CheckError):
                sr.find_fixes([changes("amd64", (old, new))], FakeApi([entry("RHSA-2026:1", [f])], {"RHSA-2026:1": good}, cves))
        for name, search in {"no RHSA": [{"released_packages": ["p-0:1-2@x86_64"]}], "lowercase id": [{"RHSA": "rhsa-2026:1", "released_packages": []}],
                             "other id": [{"RHSA": "XYZ-2026:1", "released_packages": []}], "not an entry": ["x"], "id not a string": [{"RHSA": 1}]}.items():
            with self.subTest(name), self.assertRaises(sr.CheckError):
                sr.find_fixes([changes("amd64", (old, new))], FakeApi(search, {}, {}))
        with self.assertRaises(sr.CheckError):
            sr.find_fixes([changes("amd64", (old, new))], FakeApi([entry("RHSA-2026:1", [f])], {}, {}))

    def test_cve_answers_must_match_the_request(self):
        for items in ([{"CVE": "CVE-2026-1001", "severity": "low"}, {"CVE": "CVE-2026-1001", "severity": "low"}], [{"CVE": "CVE-9", "severity": "low"}]):
            api = FakeApi()
            api.get = lambda path, params=(), items=items: items if dict(params)["page"] == 1 else []
            with self.assertRaises(sr.CheckError):
                sr.severities(api, ["CVE-2026-1001"])

    def test_malformed_changes_fail(self):
        good = changes("amd64", (A("p", "1", "1"), A("p", "1", "2")))
        for name, bad in {"architecture": {**good, "architecture": "s390x"}, "no list": {"architecture": "amd64"}, "not a dict": [],
                          "wrong package arch": changes("amd64", (A("p", "1", "1", "aarch64"), A("p", "1", "2", "aarch64"))),
                          "renamed": changes("amd64", (A("p", "1", "1"), A("q", "1", "2"))),
                          "bad epoch": changes("amd64", (A("p", "1", "1"), {**A("p", "1", "2"), "epoch": "0"})),
                          "bad version": changes("amd64", (A("p", "1", "1"), A("p", "1 2", "2"))), "entry": {**good, "changed": ["x"]}}.items():
            with self.subTest(name), self.assertRaises(sr.CheckError):
                sr.find_fixes([bad], FakeApi())
        with self.assertRaises(sr.CheckError):
            sr.find_fixes([good, good], FakeApi())


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        server = self.server
        server.requests.append(self.path)
        status, body, headers = server.script[min(len(server.requests), len(server.script)) - 1]
        self.send_response(status)
        for key, value in headers.items():
            self.send_header(key, value)
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


class Http(unittest.TestCase):
    def serve(self, *script):
        server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
        server.script, server.requests = list(script), []
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(lambda: (server.shutdown(), server.server_close()))
        sleeps = []
        return server, sr.Api(f"http://127.0.0.1:{server.server_port}", sleep=sleeps.append), sleeps

    def test_retries_server_errors_then_succeeds(self):
        server, api, sleeps = self.serve((503, b"", {}), (429, b"", {}), (200, b'[1]', {}))
        self.assertEqual([1], api.get("/x"))
        self.assertEqual(3, len(server.requests))
        self.assertEqual(2, len(sleeps))

    def test_gives_up_after_bounded_attempts(self):
        server, api, _ = self.serve((500, b"", {}))
        with self.assertRaises(sr.CheckError):
            api.get("/x")
        self.assertEqual(sr.ATTEMPTS, len(server.requests))

    def test_client_error_is_not_retried(self):
        server, api, _ = self.serve((404, b"", {}))
        with self.assertRaises(sr.CheckError):
            api.get("/x")
        self.assertEqual(1, len(server.requests))

    def test_invalid_json_fails(self):
        _, api, _ = self.serve((200, b"<html>", {}))
        with self.assertRaises(sr.CheckError):
            api.get("/x")

    def test_response_size_is_bounded(self):
        original = sr.MAX_RESPONSE_BYTES
        sr.MAX_RESPONSE_BYTES = 10
        try:
            _, api, _ = self.serve((200, b"[" + b"1," * 20 + b"1]", {}))
            with self.assertRaises(sr.CheckError):
                api.get("/x")
        finally:
            sr.MAX_RESPONSE_BYTES = original

    def test_redirects_are_not_followed(self):
        server, api, _ = self.serve((302, b"", {"Location": "http://example.invalid/"}))
        with self.assertRaises(sr.CheckError):
            api.get("/x")
        self.assertEqual(1, len(server.requests))

    def test_only_the_red_hat_api_or_loopback_is_accepted(self):
        for base in ("https://example.com/hydra/rest/securitydata", "http://access.redhat.com/hydra/rest/securitydata", "http://10.0.0.1:80"):
            with self.subTest(base), self.assertRaises(sr.CheckError):
                sr.Api(base)
        self.assertEqual(sr.API_BASE, sr.Api().base)


if __name__ == "__main__":
    unittest.main()
