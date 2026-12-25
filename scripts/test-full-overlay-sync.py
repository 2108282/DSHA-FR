#!/usr/bin/env python3
"""Small isolated Full overlay fixture.

The real Full package is intentionally not built here.  This test exercises the
two places where the same ``rootfs-overlay`` is applied:

* ``tools/dynamic-rootfs-merge.sh`` (base tar + overlay -> output tar), and
* the Full installer operation used by ``magisk-module/customize.sh``
  (ZIP ``rootfs-overlay/`` extraction followed by ``cp -af``).

The fixture keeps only package manifests, links, and the built-in list.  It
asserts the published smooth-stream 0.12.2 entity, profile dependencies and
bundles, both link layers, and all six built-in names without touching a real
rootfs or performing a Full build.
"""
from __future__ import annotations

import io
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile


WORKTREE = Path(__file__).resolve().parents[1]
WORKSPACE = WORKTREE.parent.parent
SOURCE_ROOT = WORKSPACE / "deliverables/rootfs-slim-20261212/unpacked"
PLAN_PATH = WORKSPACE / "deliverables/full-audit-20261212/full-fix-sync-plan.json"
INVENTORY_PATH = WORKSPACE / "deliverables/rootfs-slim-20261212/inventory.json"
VERIFY_PATH = WORKSPACE / "deliverables/release-0.3.0-alpha.1/full-overlay-sync-verification.json"

BUILTINS = (
    "dsh-device-shell-guide",
    "dsh-task-notifier",
    "dsh-status-overlay",
    "dsh-mobile-lite",
    "dsh-quickchat-gesture",
    "dsh-smooth-stream",
)
OFFICIAL = ("@deepseek-ai/dsh-base", "@deepseek-ai/dsh-web-app")


def entity_path(root: Path, name: str) -> Path:
    if name == "dsh-mobile-lite" or name == "dsh-quickchat-gesture" or name == "dsh-smooth-stream":
        return root / "root" / name
    return root / "root" / ("dsha-" + name.removeprefix("dsh-"))


def package(name: str, version: str) -> dict:
    return {"name": name, "version": version, "type": "module", "main": "lib/index.js"}


def write_json(path: Path, value: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def make_base(root: Path) -> None:
    """Create the published-base shape without copying a production rootfs."""
    for directory in (
        root / "root/.dsh/profiles/web/node_modules",
        root / "usr/local/lib/node_modules",
    ):
        directory.mkdir(parents=True, exist_ok=True)

    # Keep the verified published smooth manifest byte-for-byte in the fixture.
    smooth_source = SOURCE_ROOT / "root/dsh-smooth-stream/package.json"
    smooth_target = entity_path(root, "dsh-smooth-stream") / "package.json"
    smooth_target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(smooth_source, smooth_target)

    versions = {
        "dsh-device-shell-guide": "0.1.19",
        "dsh-task-notifier": "0.1.0",
        "dsh-status-overlay": "0.1.0",
        "dsh-mobile-lite": "1.0.14",
        "dsh-quickchat-gesture": "0.1.0",
    }
    for name, version in versions.items():
        write_json(entity_path(root, name) / "package.json", package(name, version))

    deps = {name: "link:/root/" + entity_path(root, name).relative_to(root / "root").as_posix()
            for name in BUILTINS}
    write_json(
        root / "root/.dsh/profiles/web/package.json",
        {
            "name": "dsh-profile-web",
            "private": True,
            "dependencies": deps,
            "dsh": {"profile": {"bundles": list(OFFICIAL + BUILTINS), "patchReload": "startup"}},
        },
    )
    (root / "root/dsha-builtin.txt").write_text("\n".join(BUILTINS) + "\n", encoding="utf-8")
    lifecycle = root / "root/.dsh/plugin-lifecycle.py"
    lifecycle.write_text("base lifecycle\n", encoding="utf-8")
    lifecycle.chmod(0o644)
    for name in ("plugin-manager.py", "register-builtin-plugins.py"):
        path = root / "root/.dsh" / name
        path.write_text("base " + name + "\n", encoding="utf-8")
        path.chmod(0o755)

    # Published Mobile paths include setgid directories and group-readable files.
    for rel, mode in (
        ("root/dsh-mobile-lite/package.json", 0o660),
        ("root/dsh-mobile-lite/lib", 0o2770),
        ("root/dsh-mobile-lite/lib/types", 0o2755),
        ("root/dsh-mobile-lite/src", 0o2770),
        ("root/dsh-mobile-lite/src/client", 0o2770),
        ("root/dsh-mobile-lite/src/client/effects", 0o2770),
    ):
        path = root / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        if not path.exists():
            path.mkdir()
        path.chmod(mode)

    # The links are part of the published base and must remain valid after
    # either overlay operation.  Use absolute targets exactly as the runtime
    # expects, not links into this temporary fixture.
    for name in BUILTINS:
        target = "/root/" + entity_path(root, name).relative_to(root / "root").as_posix()
        for parent in (root / "root/.dsh/profiles/web/node_modules", root / "usr/local/lib/node_modules"):
            link = parent / name
            link.parent.mkdir(parents=True, exist_ok=True)
            link.symlink_to(target, target_is_directory=True)


def make_overlay(directory: Path) -> None:
    """Build a minimal ZIP/overlay from the tracked, verified Full overlay."""
    for rel in (
        "root/dsh-mobile-lite/package.json",
        "root/dsha-device-shell-guide/package.json",
        "root/dsh-quickchat-gesture/package.json",
        "root/dsh-quickchat-gesture/lib/client.js",
        "root/.dsh/plugin-lifecycle.py",
        "root/.dsh/plugin-manager.py",
        "root/.dsh/register-builtin-plugins.py",
        "root/dsha-builtin.txt",
    ):
        source = WORKTREE / "rootfs-overlay" / rel
        target = directory / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, target)
    # Exercise existing setgid directories in the outer ZIP, not only the tar.
    for rel in ("root/dsh-mobile-lite/lib/types", "root/dsh-mobile-lite/src/client/effects"):
        (directory / rel).mkdir(parents=True, exist_ok=True)


def apply_customize_overlay(root: Path, archive: Path) -> None:
    """Execute the installer’s ZIP extraction + cp -af operation in isolation."""
    unpack = root.parent / "customize-overlay"
    unpack.mkdir()
    subprocess.run(
        ["unzip", "-q", "-o", str(archive), "rootfs-overlay/*", "rootfs-overlay-metadata.txt", "-d", str(unpack)],
        check=True,
        capture_output=True,
        text=True,
    )
    source = unpack / "rootfs-overlay"
    # Info-ZIP strips setgid by default.  Run the real installer helper to restore it.
    assert stat.S_IMODE((source / "root/dsh-mobile-lite/src/client/effects").stat().st_mode) == 0o770
    installer = (WORKTREE / "magisk-module/customize.sh").read_text(encoding="utf-8")
    helper = re.search(r"^apply_full_overlay_metadata\(\) \{.*?^\}", installer, re.M | re.S)
    assert helper is not None
    subprocess.run(["sh", "-c", helper.group() + '\napply_full_overlay_metadata "$1" "$2"',
                    "fixture", str(unpack / "rootfs-overlay-metadata.txt"), str(source)], check=True)
    subprocess.run(["cp", "-af", str(source) + "/.", str(root) + "/"], check=True)


def inspect_state(root: Path) -> dict:
    smooth = entity_path(root, "dsh-smooth-stream") / "package.json"
    profile = root / "root/.dsh/profiles/web/package.json"
    manifest = json.loads(profile.read_text(encoding="utf-8"))
    builtins = [line.strip() for line in (root / "root/dsha-builtin.txt").read_text().splitlines() if line.strip()]
    links = {}
    for layer, parent in (
        ("profile", root / "root/.dsh/profiles/web/node_modules"),
        ("global", root / "usr/local/lib/node_modules"),
    ):
        links[layer] = {name: os.readlink(parent / name) for name in BUILTINS}
    state = {
        "smooth_entity": {
            "exists": smooth.is_file(),
            "version": json.loads(smooth.read_text(encoding="utf-8"))["version"],
        },
        "profile_dependencies": manifest.get("dependencies", {}),
        "profile_bundles": manifest.get("dsh", {}).get("profile", {}).get("bundles", []),
        "links": links,
        "builtin_names": builtins,
        "metadata_modes": {
            "mobile_package": oct(stat.S_IMODE((root / "root/dsh-mobile-lite/package.json").stat().st_mode)),
            "mobile_effects_directory": oct(stat.S_IMODE((root / "root/dsh-mobile-lite/src/client/effects").stat().st_mode)),
            "plugin_lifecycle": oct(stat.S_IMODE((root / "root/.dsh/plugin-lifecycle.py").stat().st_mode)),
        },
    }
    expected_deps = {name: "link:/root/" + entity_path(root, name).relative_to(root / "root").as_posix()
                     for name in BUILTINS}
    expected_links = {name: "/root/" + entity_path(root, name).relative_to(root / "root").as_posix() for name in BUILTINS}
    gesture = root / "root/dsh-quickchat-gesture"
    assert json.loads((gesture / "package.json").read_text())["version"] == "1.0.4"
    assert (gesture / "lib/client.js").read_bytes() == (WORKTREE / "rootfs-overlay/root/dsh-quickchat-gesture/lib/client.js").read_bytes()
    assert state["smooth_entity"] == {"exists": True, "version": "0.12.2"}, state
    assert state["profile_dependencies"] == expected_deps, state
    assert state["profile_bundles"] == list(OFFICIAL + BUILTINS), state
    assert state["builtin_names"] == list(BUILTINS), state
    assert state["links"]["profile"] == expected_links, state
    assert state["links"]["global"] == expected_links, state
    assert state["metadata_modes"] == {
        "mobile_package": "0o660",
        "mobile_effects_directory": "0o2770",
        "plugin_lifecycle": "0o644",
    }, state
    return state


def run_dynamic_fixture() -> dict:
    with tempfile.TemporaryDirectory(prefix="dsha-full-overlay-dynamic-") as directory:
        root = Path(directory)
        base_root = root / "base-root"
        base_root.mkdir()
        make_base(base_root)
        base_tar = root / "base.tar.gz"
        with tarfile.open(base_tar, "w:gz") as archive:
            archive.add(base_root, arcname=".", recursive=True)
        overlay = root / "overlay"
        make_overlay(overlay)
        output = root / "merged.tar.gz"
        subprocess.run(
            ["bash", str(WORKTREE / "tools/dynamic-rootfs-merge.sh"), str(base_tar), str(overlay), str(output)],
            cwd=WORKTREE,
            check=True,
            capture_output=True,
            text=True,
            timeout=60,
        )
        merged = root / "merged-root"
        merged.mkdir()
        with tarfile.open(output, "r:gz") as archive:
            archive.extractall(merged)
        return inspect_state(merged)


def run_customize_fixture() -> dict:
    with tempfile.TemporaryDirectory(prefix="dsha-full-overlay-customize-") as directory:
        root = Path(directory) / "rootfs"
        root.mkdir(parents=True)
        make_base(root)
        base_tar = Path(directory) / "base.tar.gz"
        with tarfile.open(base_tar, "w:gz") as archive:
            archive.add(root, arcname=".", recursive=True)
        overlay = Path(directory) / "rootfs-overlay"
        make_overlay(overlay)
        metadata = Path(directory) / "rootfs-overlay-metadata.txt"
        subprocess.run(
            [sys.executable, str(WORKTREE / "tools/align-full-overlay-metadata.py"),
             str(base_tar), str(overlay), str(metadata)],
            check=True,
            capture_output=True,
            text=True,
        )
        archive = Path(directory) / "fixture.zip"
        subprocess.run(["zip", "-r", "-0", str(archive), "rootfs-overlay", metadata.name],
                       cwd=directory, check=True, capture_output=True, text=True)
        apply_customize_overlay(root, archive)
        installer = (WORKTREE / "magisk-module/customize.sh").read_text(encoding="utf-8")
        assert 'chmod 755 "$ROOTFS_DIR/$rel_path"' not in installer
        assert 'chmod 1777 "$ROOTFS_DIR/tmp"' in installer
        assert not (root / metadata.name).exists()
        return inspect_state(root)


def hash_evidence() -> list[dict]:
    plan = json.loads(PLAN_PATH.read_text(encoding="utf-8"))
    inventory = json.loads(INVENTORY_PATH.read_text(encoding="utf-8"))
    entries = [item["path"] for item in plan["directory_files"] if item["type"] == "0"]
    entries.extend(plan["sync_exact_files"])
    evidence = []
    for rel in entries:
        source = SOURCE_ROOT / rel
        target = WORKTREE / "rootfs-overlay" / rel
        expected = inventory[rel]["sha256"]
        import hashlib
        source_sha = hashlib.sha256(source.read_bytes()).hexdigest()
        target_sha = hashlib.sha256(target.read_bytes()).hexdigest()
        assert source_sha == expected == target_sha, (rel, source_sha, expected, target_sha)
        evidence.append({
            "path": rel,
            "kind": "directory" if rel in {item["path"] for item in plan["directory_files"]} else "exact",
            "bytes": source.stat().st_size,
            "inventory_sha256": expected,
            "source_sha256": source_sha,
            "overlay_sha256": target_sha,
            "match": True,
        })
    return evidence


class FullOverlaySyncTest(unittest.TestCase):
    def test_installer_rejects_invalid_mode_and_escaping_manifest_paths(self):
        installer = (WORKTREE / "magisk-module/customize.sh").read_text(encoding="utf-8")
        helper = re.search(r"^apply_full_overlay_metadata\(\) \{.*?^\}", installer, re.M | re.S)
        self.assertIsNotNone(helper)
        with tempfile.TemporaryDirectory(prefix="dsha-overlay-invalid-") as directory:
            root = Path(directory)
            overlay = root / "overlay"
            overlay.mkdir()
            outside = root / "outside"
            outside.write_bytes(b"fixture")
            outside.chmod(0o600)
            metadata = root / "metadata.txt"
            for entry in ("0777\t../outside\n", "0777\t/outside\n", "0999\t.\n"):
                metadata.write_text(entry)
                result = subprocess.run(
                    ["sh", "-c", helper.group() + '\napply_full_overlay_metadata "$1" "$2"',
                     "fixture", str(metadata), str(overlay)], capture_output=True, text=True)
                self.assertNotEqual(0, result.returncode, entry)
                self.assertEqual(0o600, stat.S_IMODE(outside.stat().st_mode))

    def test_both_overlay_paths_and_published_plugin_state(self):
        dynamic = run_dynamic_fixture()
        customize = run_customize_fixture()
        self.assertEqual(dynamic, customize)
        self.assertEqual("0.12.2", dynamic["smooth_entity"]["version"])
        self.assertEqual(list(BUILTINS), dynamic["builtin_names"])


def main() -> None:
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(FullOverlaySyncTest)
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    if not result.wasSuccessful():
        raise SystemExit(1)
    dynamic = run_dynamic_fixture()
    customize = run_customize_fixture()
    report = {
        "schema": 1,
        "scope": "Full rootfs-overlay synchronization",
        "worktree": str(WORKTREE),
        "source": "deliverables/rootfs-slim-20261212/unpacked (inventory-verified)",
        "sync": {
            "published_directory_files": 35,
            "published_exact_files": 4,
            "published_regular_files": 39,
            "mobile_inventory_regular_files": 32,
            "mobile_regular_files_with_existing_gitignore": 33,
            "guide_regular_files": 3,
            "node_modules_guide": "omitted from tracked overlay; published base symlink retained",
        },
        "files": hash_evidence(),
        "fixture_tests": {
            "dynamic_rootfs_merge": {"status": "passed", "state": dynamic},
            "customize_zip_rootfs_overlay_cp_af": {"status": "passed", "state": customize},
        },
        "assertions": {
            "smooth_stream_entity_version": "0.12.2",
            "profile_dependencies_and_bundles": "six builtins plus two official bundles",
            "profile_and_global_links": "all six target /root/<entity>",
            "builtin_names": list(BUILTINS),
        },
    }
    VERIFY_PATH.parent.mkdir(parents=True, exist_ok=True)
    VERIFY_PATH.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(json.dumps({"verification": str(VERIFY_PATH), "files": len(report["files"]), "tests": "passed"}, ensure_ascii=False))


if __name__ == "__main__":
    main()
