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
        self.module_prop = b"version=0.3.0-rc.1-u1\nversionCode=167\n"
        self.inner[VERIFY.DSH_PACKAGE] = regular(encoded({
            "name": "@deepseek-ai/dsh", "version": "0.3.0-rc.1"}))
        self.inner[VERIFY.SCHEMASTERY + "/package.json"] = regular(b"{}\n")
        self.inner[VERIFY.SMOOTH_DEP] = {"target": "/" + VERIFY.SCHEMASTERY, "mode": 0o777}
        compat = ">=0.2.3-alpha.3 <0.4.0 || >=0.3.0-alpha.1 <0.4.0"
        self.package = {
            "name": "dsh-smooth-stream", "version": "0.12.4", "main": "lib/index.js",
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
            if path in VERIFY.GUIDE + VERIFY.MANAGEMENT or path.startswith(VERIFY.MOBILE):
                self.overlay[path] = copy.deepcopy(entry)
        self.base = copy.deepcopy(self.inner)
        self.pin_release()

    def pin_release(self):
        self.release = {"version": "0.12.4", "source_commit": "a" * 40,
                        "files": {path.removeprefix(VERIFY.SMOOTH_ROOT):
                                  hashlib.sha256(entry["data"]).hexdigest()
                                  for path, entry in self.base.items()
                                  if path.startswith(VERIFY.SMOOTH_ROOT) and "data" in entry}}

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
            add("module.prop", self.module_prop)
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

    def test_fresh_base_inheritance_passes_all_checks(self):
        status, report = self.run_verifier()
        self.assertEqual(status, 0, report)
        self.assertTrue(report["passed"])
        self.assertEqual(report["versions"]["dsh"], "0.3.0-rc.1")
        self.assertEqual(report["checks"]["smooth_stream_release"]["release_files"], 5)

    def test_repository_manifest_for_0124(self):
        release = json.loads(VERIFY.SMOOTH_RELEASE.read_text(encoding="utf-8"))
        self.assertEqual(release["version"], "0.12.4")
        self.assertEqual(len(release["files"]), 83)
        self.assertTrue(VERIFY.SMOOTH_REQUIRED <= release["files"].keys())
        self.assertIn("docs/changes-0.12.4.md", release["files"])
        self.assertIn("dist/README.md", release["files"])

    def test_identical_base_inner_tampering_fails_release_hash(self):
        path = VERIFY.SMOOTH_ROOT + "lib/client.js"
        self.inner[path] = self.base[path] = regular(b"// tampered in both layers\n")
        status, report = self.run_verifier()
        self.assertEqual(status, 1)
        self.assertTrue(report["checks"]["overlay_content"]["passed"])
        check = report["checks"]["smooth_stream_release"]
        self.assertFalse(check["passed"])
        self.assertEqual({row["layer"] for row in check["failures"]}, {"base", "inner"})

    def test_smooth_overlay_rejected_even_if_identical(self):
        path = VERIFY.SMOOTH_ROOT + "lib/client.js"
        self.overlay[path] = self.inner[path]
        status, report = self.run_verifier()
        self.assertEqual(status, 1)
        self.assertTrue(report["checks"]["overlay_content"]["passed"])
        self.assertEqual(report["checks"]["smooth_stream_release"]["failures"][0]["layer"], "outer")

    def test_unlisted_inner_file_fails(self):
        self.inner[VERIFY.SMOOTH_ROOT + "extra.js"] = regular(b"extra")
        status, report = self.run_verifier()
        self.assertEqual(status, 1)
        self.assertIn("unlisted release entry", str(report["checks"]["smooth_stream_release"]))

    def test_unpinned_source_fails(self):
        self.release["files"].pop("src/client/index.ts")
        status, report = self.run_verifier()
        self.assertEqual(status, 1)
        self.assertIn("unlisted release entry", str(report["checks"]["smooth_stream_release"]))

    def test_missing_dependency_link_fails(self):
        for layer in (self.base, self.inner):
            layer.pop(VERIFY.SMOOTH_DEP)
        status, report = self.run_verifier()
        self.assertEqual(status, 1)
        self.assertFalse(report["checks"]["smooth_stream_release"]["passed"])

    def test_old_runtime_in_either_archive_fails(self):
        for layer in (self.base, self.inner):
            with self.subTest(layer="base" if layer is self.base else "inner"):
                old = regular(encoded({"name": "@deepseek-ai/dsh", "version": "0.3.0-alpha.1"}))
                with patch.dict(layer, {VERIFY.DSH_PACKAGE: old}):
                    status, report = self.run_verifier()
                self.assertEqual(status, 1)
                self.assertFalse(report["checks"]["dsh_version"]["passed"])

    def test_old_module_version_or_code_fails(self):
        for version, code in (("0.3.0-alpha.1", 167), ("0.3.0-rc.1-u1", 166)):
            with self.subTest(version=version, code=code):
                self.module_prop = f"version={version}\nversionCode={code}\n".encode()
                status, report = self.run_verifier()
                self.assertEqual(status, 1)
                self.assertFalse(report["checks"]["module_version"]["passed"])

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
                self.inner[path] = self.base[path] = regular(encoded(self.package))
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
