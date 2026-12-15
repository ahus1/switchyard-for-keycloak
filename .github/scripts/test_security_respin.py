#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Unit tests of security_respin.py (035, R-REL-27 to R-REL-29, R-REL-33). Usage: test_security_respin.py"""
import os
import sys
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


if __name__ == "__main__":
    unittest.main()
