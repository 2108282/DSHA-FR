#!/usr/bin/env python3
"""Small in-memory Full/base fixtures; never build or inspect a real rootfs."""
import contextlib
import copy
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import stat
import sys
import tarfile
import tempfile
import unittest
from unittest.mock import patch
import zipfile


SPEC = importlib.util.spec_from_file_location(
    "verify_full_package", Path(__file__).with_name("verify-full-package.py"))
VERIFY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(VERIFY)


def encoded(value):
    return (json.dumps(value, indent=2) + "\n").encode()


def regular(data, mode=0o644):
    return {"data": data, "mode": mode}


def tar_bytes(entries):
    output = io.BytesIO()
    with tarfile.open(fileobj=output, mode="w:gz") as archive:
        for path, entry in sorted(entries.items()):
            info = tarfile.TarInfo(path)
            info.mode = entry["mode"]
            if "target" in entry:
                info.type = tarfile.SYMTYPE
                info.linkname = entry["target"]
                archive.addfile(info)
            else:
                info.size = len(entry["data"])
                archive.addfile(info, io.BytesIO(entry["data"]))
    return output.getvalue()


class FullPackageFixtureTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="dsha-full-verifier-test-")
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.inner, self.overlay = {}, {}
        compat = ">=0.2.3-alpha.3 <0.4.0 || >=0.3.0-alpha.1 <0.4.0"
        self.package = {
            "name": "dsh-smooth-stream", "version": "0.12.3", "main": "lib/index.js",
            "engines": {"dsh": compat},
            "peerDependencies": {
                "@deepseek-ai/dsh-client-ui-chat": compat,
                "@deepseek-ai/dsh-client-ui-renderer": compat},
        }
        for name, entity in VERIFY.ENTITIES.items():
            package = {"name": name, "version": VERIFY.VERSIONS.get(name, "1.0.0")}
            if name == "dsh-smooth-stream":
                package = self.package
            self.inner[entity + "/package.json"] = regular(encoded(package))
            self.inner[entity + "/lib/index.js"] = regular(b"export default {};\n")
            for parent in ("root/.dsh/profiles/web/node_modules/", "usr/local/lib/node_modules/"):
                self.inner[parent + name] = {"target": "/" + entity, "mode": 0o777}
        self.inner[VERIFY.PROFILE] = regular(encoded({
            "dependencies": {name: "link:/" + entity for name, entity in VERIFY.ENTITIES.items()},
            "dsh": {"profile": {"bundles": ["@deepseek-ai/dsh-base", "@deepseek-ai/dsh-web-app",
                                              *VERIFY.ENTITIES]}}}))
        self.inner[VERIFY.BUILTIN] = regular(("\n".join(VERIFY.ENTITIES) + "\n").encode())
        for path in VERIFY.GUIDE + VERIFY.MANAGEMENT:
            self.inner.setdefault(path, regular(b"fixture\n"))
        self.inner[VERIFY.SMOOTH_ROOT + "cordis.patch.yml"] = regular(b"plugins: {}\n")
        self.inner[VERIFY.SMOOTH_ROOT + "lib/client.js"] = regular(b"export {};\n")
        self.inner[VERIFY.SMOOTH_ROOT + "src/client/index.ts"] = regular(b"// npm source\n")
        self.inner["etc/unrelated.conf"] = regular(b"preserved\n")
        for path, entry in self.inner.items():
            if path in VERIFY.GUIDE + VERIFY.MANAGEMENT or path.startswith(
                    (VERIFY.MOBILE, VERIFY.SMOOTH_ROOT)):
                self.overlay[path] = copy.deepcopy(entry)
        self.base = copy.deepcopy(self.inner)
        old = dict(self.package, version="0.12.2")
        self.base[VERIFY.SMOOTH_ROOT + "package.json"] = regular(encoded(old))
        self.base[VERIFY.SMOOTH_ROOT + "lib/client.js"] = regular(b"// old release\n")
        self.pin_release()

    def pin_release(self):
        self.release = {"version": "0.12.3", "source_commit": "a" * 40,
                        "files": {path.removeprefix(VERIFY.SMOOTH_ROOT):
                                  hashlib.sha256(entry["data"]).hexdigest()
                                  for path, entry in self.overlay.items()
                                  if path.startswith(VERIFY.SMOOTH_ROOT)}}

    def run_verifier(self):
        base, full, report = (self.root / name for name in ("base.tar.gz", "full.zip", "report.json"))
        base.write_bytes(tar_bytes(self.base))
        release = self.root / "smooth-stream-release.json"
        release.write_bytes(encoded(self.release))
        with zipfile.ZipFile(full, "w") as archive:
            def add(path, data, mode=0o644):
                info = zipfile.ZipInfo(path)
                info.create_system = 3
                info.external_attr = (stat.S_IFREG | mode) << 16
                archive.writestr(info, data)
            add("module.prop", b"version=0.3.0-alpha.1\nversionCode=166\n")
            for script in VERIFY.SCRIPTS:
                add("scripts/" + script, b"#!/bin/sh\n", 0o755)
            for path, entry in self.overlay.items():
                add("rootfs-overlay/" + path, entry["data"], entry["mode"])
            add("rootfs-overlay-metadata.txt", "".join(
                f"{entry['mode']:04o}\t{path}\n" for path, entry in sorted(self.overlay.items())).encode())
            add("rootfs.tar.gz", tar_bytes(self.inner))
        with patch.object(VERIFY, "SMOOTH_RELEASE", release), patch.object(
                sys, "argv", ["verify-full-package.py", str(base), str(full), str(report)]), \
                contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            status = VERIFY.main()
        return status, json.loads(report.read_text())

    def test_old_base_upgrade_passes_all_checks(self):
        status, report = self.run_verifier()
        self.assertEqual(status, 0, report)
        self.assertTrue(report["passed"])
        self.assertEqual(report["checks"]["smooth_stream_release"]["release_files"], 5)

    def test_identical_inner_outer_tampering_fails_release_hash(self):
        path = VERIFY.SMOOTH_ROOT + "lib/client.js"
        self.inner[path] = self.overlay[path] = regular(b"// tampered in both layers\n")
        status, report = self.run_verifier()
        self.assertEqual(status, 1)
        self.assertTrue(report["checks"]["overlay_content"]["passed"])
        check = report["checks"]["smooth_stream_release"]
        self.assertFalse(check["passed"])
        self.assertEqual({row["layer"] for row in check["failures"]}, {"inner", "outer"})

    def test_inner_hash_mismatch_fails(self):
        self.inner[VERIFY.SMOOTH_ROOT + "lib/client.js"] = regular(b"// stale inner\n")
        status, report = self.run_verifier()
        self.assertEqual(status, 1)
        self.assertFalse(report["checks"]["smooth_stream_release"]["passed"])

    def test_critical_entry_must_be_in_release_manifest(self):
        self.release["files"].pop("lib/client.js")
        status, report = self.run_verifier()
        self.assertEqual(status, 1)
        self.assertIn("critical entry absent", str(report["checks"]["smooth_stream_release"]["failures"]))

    def test_unsafe_release_path_fails(self):
        self.release["files"]["../escape.js"] = "a" * 64
        status, report = self.run_verifier()
        self.assertEqual(status, 1)
        self.assertIn("unsafe archive path", str(report["checks"]["smooth_stream_release"]["failures"]))

    def test_old_compatibility_declaration_fails_even_with_valid_hash(self):
        for group, key in (("engines", "dsh"),
                           ("peerDependencies", "@deepseek-ai/dsh-client-ui-chat"),
                           ("peerDependencies", "@deepseek-ai/dsh-client-ui-renderer")):
            with self.subTest(field=group + "." + key):
                original = self.package[group][key]
                self.package[group][key] = ">=0.2.3-alpha.3 <0.3.0"
                path = VERIFY.SMOOTH_ROOT + "package.json"
                self.inner[path] = self.overlay[path] = regular(encoded(self.package))
                self.pin_release()
                status, report = self.run_verifier()
                self.assertEqual(status, 1)
                self.assertEqual(report["checks"]["smooth_stream_release"]["failures"][0]["field"],
                                 group + "." + key)
                self.package[group][key] = original

    def test_existing_base_checks_still_fail_closed(self):
        for case, check in (("content", "non_overlay_file_content"),
                            ("missing", "base_paths_retained"),
                            ("mode", "base_uid_gid_mode"),
                            ("link", "base_entry_types_and_links")):
            with self.subTest(case=case):
                original = copy.deepcopy(self.inner)
                if case == "content":
                    self.inner["etc/unrelated.conf"] = regular(b"unexpected change\n")
                elif case == "missing":
                    self.inner.pop("etc/unrelated.conf")
                elif case == "mode":
                    self.inner["etc/unrelated.conf"]["mode"] = 0o600
                else:
                    self.inner["usr/local/lib/node_modules/dsh-smooth-stream"]["target"] = "/wrong"
                status, report = self.run_verifier()
                self.assertEqual(status, 1)
                self.assertFalse(report["checks"][check]["passed"])
                self.inner = original


if __name__ == "__main__":
    unittest.main()
