#!/usr/bin/env python3
"""仅使用假 root 验证 Full 清理和 Lite 迁移，不访问运行中的 profile。"""
import contextlib
import importlib.util
import io
import hashlib
import json
import os
from pathlib import Path
import tempfile
import subprocess
import tarfile
import shutil
import zipfile
import unittest
import sys
import re
import shlex

sys.dont_write_bytecode = True
from unittest.mock import patch

REPO = Path(__file__).resolve().parents[1]
ASSETS = REPO / "rootfs-overlay/root/.dsh"
NAME = "dsh-classic-chat"
GUIDE_FILES = (
    "lib/index.js", "package.json", "cordis.patch.yml",
    "skills/dsha-phone/SKILL.md", "skills/dsha-ui/SKILL.md", "skills/dsha-device/SKILL.md",
)


def load(path):
    spec = importlib.util.spec_from_file_location(path.stem, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class OrdinaryMigrationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.home = self.root / "root/.dsh"
        self.legacy = self.root / "root" / NAME
        self.managed = self.home / "plugin-src" / NAME
        self.manifest = self.home / "profiles/web/package.json"
        self.manifest.parent.mkdir(parents=True)
        self.doc = {"dependencies": {NAME: "link:/root/" + NAME, "other": "1"},
                    "dsh": {"profile": {"bundles": ["other", NAME]}}}
        self.manifest.write_text(json.dumps(self.doc))
        (self.root / "root/dsha-builtin.txt").write_text("# keep\ndsh-mobile-lite\n" + NAME + "\n")
        (self.root / "root/dsh-classic-chat-installed").touch()
        self.package(self.legacy, "active-version")
        self.module = load(ASSETS / "rootfs-migrations/ordinary-plugins.py")
        self.capture = contextlib.redirect_stdout(io.StringIO())
        self.capture.__enter__()
        self.addCleanup(self.capture.__exit__, None, None, None)

    def package(self, path, version):
        path.mkdir(parents=True)
        (path / "package.json").write_text(json.dumps({"name": NAME, "version": version,
            "dsh": {"bundle": {"patch": "cordis.patch.yml"}}}))
        (path / "cordis.patch.yml").write_text("[]")

    def migrate(self, fresh=False):
        self.module.migrate(self.root, fresh)
        return json.loads(self.manifest.read_text())

    def test_lite_preserves_authoritative_version_state_and_conflict_backup(self):
        self.package(self.managed, "stale-copy")
        marker = self.manifest.parent / "node_modules" / (NAME + ".disabled")
        marker.parent.mkdir()
        marker.touch()
        self.doc["dsh"]["profile"]["bundles"].remove(NAME)
        self.manifest.write_text(json.dumps(self.doc))
        result = self.migrate()
        self.assertEqual(self.doc["dsh"], result["dsh"])
        self.assertTrue(marker.exists())
        self.assertEqual("link:/root/.dsh/plugin-src/" + NAME, result["dependencies"][NAME])
        self.assertEqual("active-version", json.loads((self.managed / "package.json").read_text())["version"])
        backup = list((self.home / "plugin-migration-backups").glob("*/previous-plugin-src/package.json"))
        self.assertEqual(1, len(backup))
        self.assertEqual("stale-copy", json.loads(backup[0].read_text())["version"])
        self.assertFalse(self.legacy.exists())
        for path in [marker.parent / NAME, self.root / "usr/local/lib/node_modules" / NAME]:
            self.assertEqual("/root/.dsh/plugin-src/" + NAME, os.readlink(path))
        before = self.manifest.read_bytes()
        self.migrate()
        self.assertEqual(before, self.manifest.read_bytes())
        self.assertEqual(backup, list((self.home / "plugin-migration-backups").glob("*/previous-plugin-src/package.json")))

    def test_enabled_stays_enabled_and_is_classified_as_deletable(self):
        self.assertIn(NAME, self.migrate()["dsh"]["profile"]["bundles"])
        with patch.dict(os.environ, {"DSHA_TEST_ROOT": str(self.root), "DSH_HOME": "/root/.dsh"}):
            manager = load(ASSETS / "plugin-manager.py")
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            manager.cmd_list()
        payload = json.loads(output.getvalue().split("PLUGIN_RESULT: ")[-1])
        item = next(item for item in payload["items"] if item["name"] == NAME)
        self.assertFalse(item["builtin"])
        self.assertTrue(item["deletable"])
        self.assertTrue(item["enabled"])
        self.assertEqual("/root/.dsh/plugin-src/" + NAME, manager.builtin.entity_dir(NAME))

    def test_classic_can_be_deleted_and_migration_does_not_restore_it(self):
        self.migrate()
        with patch.dict(os.environ, {"DSHA_TEST_ROOT": str(self.root), "DSH_HOME": "/root/.dsh"}):
            manager = load(ASSETS / "plugin-manager.py")
        def remove_dependency(args, **kwargs):
            self.assertEqual(["dsh", "plugin", "--profile", "web", "remove", NAME], args)
            self.assertEqual(str(self.manifest.parent), kwargs["cwd"])
            self.assertEqual(str(self.home), kwargs["env"]["DSH_HOME"])
            doc = manager.builtin.read_manifest()
            doc["dependencies"].pop(NAME)
            doc["dsh"]["profile"]["bundles"].remove(NAME)
            manager.builtin.write_manifest(doc)
            return subprocess.CompletedProcess(args, 0, "", "")
        # The official writer now uses Popen, not subprocess.run. Mock its
        # adapter and forbid any real process, even when DSH exists locally.
        with patch.object(manager, "run_official_command", side_effect=remove_dependency) as command, \
             patch.object(manager.subprocess, "Popen", side_effect=AssertionError("unit test launched a real writer")):
            self.assertEqual(0, manager.cmd_delete(NAME))
        command.assert_called_once()
        self.assertFalse(self.managed.exists())
        self.assertNotIn(NAME, self.migrate()["dependencies"])
        self.assertFalse(self.managed.exists())
        self.assertFalse(self.legacy.exists())

    def test_fresh_removes_both_copies_and_only_classic_registration(self):
        self.package(self.managed, "stale-copy")
        result = self.migrate(fresh=True)
        self.assertFalse(self.legacy.exists())
        self.assertFalse(self.managed.exists())
        self.assertEqual({"other": "1"}, result["dependencies"])
        self.assertEqual(["other"], result["dsh"]["profile"]["bundles"])
        self.assertNotIn(NAME, (self.root / "root/dsha-builtin.txt").read_text())
        self.assertFalse((self.root / "root/dsh-classic-chat-installed").exists())
        self.assertEqual(result, self.migrate(fresh=True))

    def test_fresh_unlinks_absolute_targets_without_following_them(self):
        protected = self.root / "protected"
        protected.mkdir()
        links = [self.manifest.parent / "node_modules" / NAME,
                 self.root / "usr/local/lib/node_modules" / NAME]
        for link in links:
            link.parent.mkdir(parents=True, exist_ok=True)
            link.symlink_to(protected / "target")
        original_stat = Path.stat
        def protected_stat(path, *, follow_symlinks=True):
            if path in links and follow_symlinks:
                raise PermissionError("fixture: symlink target is inaccessible")
            return original_stat(path, follow_symlinks=follow_symlinks)
        protected.chmod(0)
        try:
            with patch.object(Path, "stat", protected_stat):
                self.module.migrate(self.root, fresh=True)
            for link in links:
                self.assertFalse(link.is_symlink())
            self.assertTrue(protected.exists())
        finally:
            protected.chmod(0o700)

    def test_deleted_plugin_is_not_reinstalled(self):
        self.migrate(fresh=True)
        self.assertNotIn(NAME, self.migrate()["dependencies"])
        self.assertFalse(self.managed.exists())

    def test_bad_manifest_and_symlinks_fail_before_moving_plugin(self):
        self.manifest.write_text("invalid")
        with self.assertRaises(ValueError):
            self.migrate()
        self.assertTrue(self.legacy.is_dir())
        self.manifest.write_text(json.dumps(self.doc))
        self.managed.parent.mkdir()
        self.managed.symlink_to(self.legacy)
        with self.assertRaises(ValueError):
            self.migrate()
        self.assertTrue(self.legacy.is_dir())

    def test_existing_ordinary_install_wins_over_retired_builtin(self):
        self.package(self.managed, "user-installed")
        self.doc["dependencies"][NAME] = "link:/root/.dsh/plugin-src/" + NAME
        self.manifest.write_text(json.dumps(self.doc))
        self.migrate()
        self.assertEqual("user-installed", json.loads((self.managed / "package.json").read_text())["version"])
        self.assertFalse(self.legacy.exists())
        self.assertEqual(1, len(list((self.home / "plugin-migration-backups").glob("*/previous-builtin/package.json"))))

    def test_npm_ordinary_install_is_untouched_but_excluded_from_fresh(self):
        self.migrate(fresh=True)
        npm = self.manifest.parent / "node_modules" / NAME
        self.package(npm, "npm-version")
        self.doc["dependencies"][NAME] = "^2.0.0"
        self.manifest.write_text(json.dumps(self.doc))
        self.assertEqual("^2.0.0", self.migrate()["dependencies"][NAME])
        self.assertTrue(npm.is_dir())
        self.migrate(fresh=True)
        self.assertFalse(npm.exists())

    def test_full_merge_cleans_old_base_before_plugin_scan(self):
        base = self.root / "base.tar.gz"
        output = self.root / "merged.tar.gz"
        with tarfile.open(base, "w:gz") as archive:
            archive.add(self.root / "root", arcname="root")
        clean_env = {key: value for key, value in os.environ.items()
                     if key not in ("BASH_ENV", "PYTHONHOME", "PYTHONPATH", "PYTHONSTARTUP")}
        subprocess.run(["/bin/bash", str(REPO / "tools/dynamic-rootfs-merge.sh"), str(base),
                        str(REPO / "rootfs-overlay"), str(output)], check=True,
                       stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=clean_env)
        with tarfile.open(output) as archive:
            names = archive.getnames()
            self.assertFalse(any(NAME in name for name in names))
            manifest = json.load(archive.extractfile("./root/.dsh/profiles/web/package.json"))
            self.assertNotIn(NAME, manifest["dependencies"])
            self.assertTrue(any("dsh-mobile-lite/package.json" in name for name in names))
            for name in GUIDE_FILES:
                rel = "root/dsha-device-shell-guide/" + name
                self.assertEqual(archive.extractfile("./" + rel).read(), (REPO / "rootfs-overlay" / rel).read_bytes())

    def test_full_rebuild_drops_retired_entries_from_existing_zip(self):
        project = self.root / "project"
        module = project / "magisk-module"
        (module / "scripts").mkdir(parents=True)
        (module / "META-INF").mkdir()
        (project / "scripts").mkdir()
        (project / "dist").mkdir()
        for name in ["customize.sh", "service.sh", "action.sh", "uninstall.sh", "module.prop", "scripts/start.sh"]:
            (module / name).write_text("# fixture\n")
        shutil.copy2(REPO / "scripts/build-module.sh", project / "scripts/build-module.sh")
        with tarfile.open(project / "rootfs.tar.gz", "w:gz"):
            pass
        output = project / "dist/dsha_ksu_native_full.zip"
        with zipfile.ZipFile(output, "w") as archive:
            archive.writestr("rootfs-overlay/root/" + NAME + "/package.json", "old")
        result = subprocess.run(["bash", str(project / "scripts/build-module.sh"), "full"],
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                                env=dict(os.environ, ROOTFS_SHA256=hashlib.sha256(
                                    (project / "rootfs.tar.gz").read_bytes()).hexdigest()))
        self.assertEqual(0, result.returncode, result.stdout)
        with zipfile.ZipFile(output) as archive:
            self.assertFalse(any(NAME in name for name in archive.namelist()))
            self.assertIn("rootfs.tar.gz", archive.namelist())
            self.assertFalse(any(name.startswith("patches/") for name in archive.namelist()))

    def test_missing_builtin_file_gets_nonclassic_defaults(self):
        (self.root / "root/dsha-builtin.txt").unlink()
        self.migrate()
        self.assertNotIn(NAME, (self.root / "root/dsha-builtin.txt").read_text())
        self.assertIn("dsh-quickchat-gesture", (self.root / "root/dsha-builtin.txt").read_text())


class DistributionCleanupTest(unittest.TestCase):
    """只打包临时项目、运行隔离的日志片段和假 root 迁移。"""

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="dsha-cleanup-test-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def lite_project(self, *, with_update=True):
        project = self.root / "project"
        module = project / "magisk-module"
        shutil.copytree(REPO / "magisk-module", module)
        shutil.copytree(REPO / "rootfs-overlay", project / "rootfs-overlay")
        if with_update:
            shutil.copytree(REPO / "lite-update", project / "lite-update")
        else:
            empty = project / "lite-update/rootfs-overlay"
            empty.mkdir(parents=True)
            (empty / ".gitkeep").touch()
        (project / "scripts").mkdir()
        shutil.copy2(REPO / "scripts/build-module.sh", project / "scripts/build-module.sh")
        return project

    def build_lite(self, project):
        result = subprocess.run(["bash", str(project / "scripts/build-module.sh"), "--lite"],
                                capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        return project / "dist/dsha_ksu_native_lite.zip"

    def install_lite(self, package, data, apply_scripts=True, *, apply_container=False):
        with zipfile.ZipFile(package) as archive:
            installer = archive.read("customize.sh").decode()
        installer = installer.replace('DATA_DIR="/data/adb/dsha"', 'DATA_DIR="$TEST_DATA"')
        installer = installer.replace('ACTIVE_MOD="/data/adb/modules/dsha_native"',
                                      'ACTIVE_MOD="$TEST_ACTIVE"')
        harness = '''
ui_print() { printf '%s\\n' "$*"; }
abort() { printf '%s\\n' "$*" >&2; exit 1; }
getevent() {
    case "$title" in
        *rootfs-overlay*) printf '%s\\n' "$TEST_CONTAINER_KEY" ;;
        *) printf '%s\\n' "$TEST_KEY" ;;
    esac
}
timeout() { shift; "$@"; }
'''
        env = dict(os.environ, ZIPFILE=str(package), MODPATH=str(self.root / "installed"),
                    TEST_DATA=str(data), TEST_ACTIVE=str(self.root / "inactive"),
                    TEST_KEY="KEY_VOLUMEUP" if apply_scripts else "KEY_VOLUMEDOWN",
                    TEST_CONTAINER_KEY="KEY_VOLUMEUP" if apply_container else "KEY_VOLUMEDOWN")
        result = subprocess.run(["sh", "-s"], input=harness + installer,
                                env=env, capture_output=True, text=True, timeout=5)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        return result.stdout

    def test_lite_preserves_base_scripts_and_skipping_leaves_environment_untouched(self):
        project = self.lite_project()
        # Even historical patch sources and shared overlay must not enter Lite implicitly.
        package = self.build_lite(project)
        with zipfile.ZipFile(package) as archive:
            files = {name for name in archive.namelist() if not name.endswith("/")}
            expected = {"module.prop", "customize.sh", "service.sh", "action.sh", "uninstall.sh"}
            expected.update(str(p.relative_to(project / "magisk-module")) for p in
                            (project / "magisk-module/META-INF").rglob("*") if p.is_file())
            expected.update(str(p.relative_to(project / "magisk-module")) for p in
                            (project / "magisk-module/scripts").rglob("*") if p.is_file())
            payload = project / "lite-update/rootfs-overlay/root/dsh-mobile-lite"
            expected.update(str(p.relative_to(project / "lite-update")) for p in
                            payload.rglob("*") if p.is_file() and p.name != ".gitkeep")
            expected.add("coordinated-update.list")
            for name in ("dsha-lan-proxy.js", "dsha-lan-config.js", "dsha-lan-runtime.js", "dsha-lan.patch.yml",
                         "dsha-startup-log.js", "dsha-startup.patch.yml", "plugin-manager.py"):
                expected.add("rootfs-overlay/root/.dsh/" + name)
            coordinated = set(archive.read("coordinated-update.list").decode().splitlines())
            self.assertIn("scripts/start.sh", coordinated)
            for name in ("dsha-freezer.patch.yml", "dsha-freezer.cjs", "freezer-activity.cjs", "freezer-bridge.cjs"):
                entry = "rootfs-overlay/root/.dsh/" + name
                expected.add(entry)
                self.assertIn(entry, coordinated)
                self.assertEqual(archive.read(entry), (REPO / entry).read_bytes(), name)
            for name in GUIDE_FILES:
                entry = "rootfs-overlay/root/dsha-device-shell-guide/" + name
                expected.add(entry)
                self.assertIn(entry, coordinated)
                self.assertEqual(archive.read(entry), (REPO / entry).read_bytes(), name)
            for plugin in ('dsha-status-overlay', 'dsha-task-notifier'):
                for name in ('lib/index.js', 'lib/events.js', 'package.json', 'cordis.patch.yml'):
                    entry = f'rootfs-overlay/root/{plugin}/{name}'
                    expected.add(entry)
                    self.assertNotIn(entry, coordinated)
                    self.assertEqual(archive.read(entry), (REPO / entry).read_bytes(), entry)
            for name in ("lib/index.js", "lib/client.js", "lib/types/index.d.ts", "package.json", "cordis.patch.yml", "README.md"):
                expected.add("rootfs-overlay/root/dsh-quickchat-gesture/" + name)
            smooth_payload = project / "lite-update/rootfs-overlay/root/dsh-smooth-stream"
            self.assertTrue((smooth_payload / "package.json").is_file())
            self.assertFalse((smooth_payload / "node_modules").exists())
            expected.update(str(p.relative_to(project / "lite-update")) for p in
                            smooth_payload.rglob("*") if p.is_file() and p.name != ".gitkeep")
            self.assertEqual(expected, files)
            self.assertEqual(8, len([name for name in files if name.startswith("scripts/")]))
            self.assertFalse(any(name.startswith("patches/") or name == "rootfs.tar.gz" for name in files))
            metadata = archive.read("module.prop").decode().splitlines()
            self.assertIn("version=0.4.1-u2", metadata)
            self.assertIn("versionCode=172", metadata)
            full_metadata = (project / "magisk-module/module.prop").read_text().splitlines()
            self.assertIn("version=0.4.1-u2", full_metadata)
            self.assertIn("versionCode=172", full_metadata)
        data = self.root / "data"
        (data / "rootfs/usr").mkdir(parents=True)
        sentinel = data / "existing-user-file"
        sentinel.write_text("unchanged")
        # A reused installer directory must not resurrect old update assets.
        (self.root / "installed/scripts").mkdir(parents=True)
        (self.root / "installed/scripts/term.sh").write_text("stale script")
        (self.root / "installed/rootfs-overlay/root").mkdir(parents=True)
        (self.root / "installed/rootfs-overlay/root/old-file").write_text("stale overlay")
        output = self.install_lite(package, data, apply_scripts=False)
        self.assertIn("已跳过 rootfs-overlay", output)
        self.assertIn("已跳过基础脚本覆盖", output)
        self.assertEqual("unchanged", sentinel.read_text())
        self.assertFalse((data / "scripts").exists())
        self.assertEqual([], list((data / "rootfs/usr").iterdir()))
        self.assertFalse((data / "rootfs/root").exists())

    def test_lite_mobile_update_without_scripts(self):
        project = self.lite_project()
        package = self.build_lite(project)
        data = self.root / "data"
        (data / "rootfs/usr").mkdir(parents=True)
        mobile = data / "rootfs/root/dsh-mobile-lite"
        mobile.mkdir(parents=True)
        (mobile / "package.json").write_text('{"version":"1.0.14"}')
        (mobile / "patches").mkdir()
        (mobile / "patches/command-menu-focus.mjs").write_text("throw Error('old plugin')")
        sentinel = mobile / "patches/command-menu-focus.local/deployment.json"
        sentinel.parent.mkdir()
        sentinel.write_text("existing backup")
        guide = data / "rootfs/root/dsha-device-shell-guide"
        (guide / "lib").mkdir(parents=True)
        (guide / "lib/index.js").write_text("original full guide")
        smooth = data / "rootfs/root/dsh-smooth-stream"
        (smooth / "node_modules/@deepseek-ai").mkdir(parents=True)
        (smooth / "package.json").write_text('{"name":"dsh-smooth-stream","version":"0.12.4"}')
        sm_link = smooth / "node_modules/@deepseek-ai/schemastery"
        sm_link.symlink_to("/usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/schemastery")
        (data / "rootfs/root/dsh-smooth-stream-installed").touch()
        output = self.install_lite(package, data, apply_scripts=False, apply_container=True)
        self.assertIn("rootfs-overlay 已应用", output)
        self.assertIn("已跳过基础脚本覆盖", output)
        self.assertFalse((data / "scripts").exists())
        self.assertEqual("existing backup", sentinel.read_text())
        self.assertEqual((REPO / "rootfs-overlay/root/.dsh/plugin-manager.py").read_bytes(),
                         (data / "rootfs/root/.dsh/plugin-manager.py").read_bytes())
        for plugin in ('dsha-status-overlay', 'dsha-task-notifier'):
            for name in ('lib/index.js', 'lib/events.js', 'package.json', 'cordis.patch.yml'):
                rel = Path('root') / plugin / name
                self.assertEqual((REPO / 'rootfs-overlay' / rel).read_bytes(),
                                 (data / 'rootfs' / rel).read_bytes(), rel)
        # Native LAN migration must not install half of its protocol when scripts were skipped.
        for name in ("dsha-lan-proxy.js", "dsha-lan-config.js", "dsha-lan-runtime.js", "dsha-lan.patch.yml",
                     "dsha-freezer.patch.yml", "dsha-freezer.cjs", "freezer-activity.cjs", "freezer-bridge.cjs"):
            self.assertFalse((data / 'rootfs/root/.dsh' / name).exists())
        # The old startup script does not expose the bundled skill directory.
        self.assertEqual((guide / "lib/index.js").read_text(), "original full guide")
        for name in GUIDE_FILES[1:]:
            self.assertFalse((guide / name).exists(), name)
        gesture = Path("root/dsh-quickchat-gesture")
        self.assertEqual("1.0.4", json.loads((data / "rootfs" / gesture / "package.json").read_text())["version"])
        for name in ("lib/index.js", "lib/client.js", "lib/types/index.d.ts", "package.json", "cordis.patch.yml", "README.md"):
            self.assertEqual((REPO / "rootfs-overlay" / gesture / name).read_bytes(),
                             (data / "rootfs" / gesture / name).read_bytes(), name)
        self.assertEqual("0.12.5", json.loads((smooth / "package.json").read_text())["version"])
        self.assertTrue(sm_link.is_symlink())
        self.assertEqual("/usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/schemastery",
                         os.readlink(sm_link))
        self.assertTrue((data / "rootfs/root/dsh-smooth-stream-installed").exists())
        for name in ("lib/index.js", "lib/client.js", "lib/client.js.map", "package.json", "cordis.patch.yml", "LICENSE", "docs/changes-0.12.5.md"):
            self.assertEqual((REPO / "rootfs-overlay/root/dsh-smooth-stream" / name).read_bytes(),
                             (smooth / name).read_bytes(), name)
        self.assertEqual("1.0.16", json.loads((mobile / "package.json").read_text())["version"])
        for name in ("lib/index.js", "lib/client.js", "cordis.patch.yml", "patches/command-menu-focus.mjs",
                     "patches/typescript.mjs", "vendor/typescript/typescript.cjs",
                     "vendor/typescript/LICENSE.txt", "vendor/typescript/ThirdPartyNoticeText.txt"):
            self.assertEqual((REPO / "rootfs-overlay/root/dsh-mobile-lite" / name).read_bytes(),
                             (mobile / name).read_bytes(), name)
        subprocess.run(["node", "--input-type=module", "-e", """
            import assert from 'node:assert/strict'
            import { createRequire } from 'node:module'
            const require = createRequire(import.meta.url)
            const parser = require.resolve('./vendor/typescript/typescript.cjs')
            const host = await import('./lib/index.js')
            assert.equal(typeof host.apply, 'function')
            assert.equal(require.cache[parser], undefined)
            const {parse} = await import('./patches/command-menu-focus.mjs')
            assert.equal(parse('const x = 1', 'example.js').statements.length, 1)
            assert.equal(require.cache[parser].exports.version, '6.0.3')
        """], cwd=mobile, check=True)

    def test_lite_selective_copy_preserves_empty_directories_and_permissions(self):
        project = self.lite_project()
        assets = project / "lite-update/rootfs-overlay/root/dsh-test-assets"
        (assets / "empty").mkdir(parents=True)
        (assets / "empty").chmod(0o750)
        (assets / "data.txt").write_text("fixture")
        (assets / "data.txt").chmod(0o640)
        package = self.build_lite(project)
        for apply_scripts in (False, True):
            with self.subTest(apply_scripts=apply_scripts):
                data = self.root / ("data-both" if apply_scripts else "data-container-only")
                (data / "rootfs/usr").mkdir(parents=True)
                self.install_lite(package, data, apply_scripts=apply_scripts, apply_container=True)
                target = data / "rootfs/root/dsh-test-assets"
                self.assertTrue((target / "empty").is_dir())
                self.assertEqual(0o750, (target / "empty").stat().st_mode & 0o777)
                self.assertEqual([], list((target / "empty").iterdir()))
                self.assertEqual(0o640, (target / "data.txt").stat().st_mode & 0o777)
                self.assertEqual("fixture", (target / "data.txt").read_text())

    def test_lite_coordinated_lan_and_device_guide_apply_when_both_steps_confirmed(self):
        project = self.lite_project()
        package = self.build_lite(project)
        data = self.root / "data"
        (data / "rootfs/usr").mkdir(parents=True)
        user_skill = data / "rootfs/root/.dsh/skills/dsha-phone/SKILL.md"
        user_skill.parent.mkdir(parents=True)
        user_skill.write_text("user-owned skill")
        self.install_lite(package, data, apply_scripts=True, apply_container=True)
        self.assertEqual(user_skill.read_text(), "user-owned skill")
        for entry in (project / "lite-update/coordinated-update.list").read_text().splitlines():
            if entry.startswith("rootfs-overlay/"):
                source = project / "lite-update" / entry
                target = data / "rootfs" / entry.removeprefix("rootfs-overlay/")
            else:
                source = project / "magisk-module" / entry
                target = data / entry
            self.assertEqual(source.read_bytes(), target.read_bytes(), entry)

    def test_lite_script_only_keeps_coordinated_scripts_while_updating_independent_scripts(self):
        project = self.lite_project()
        package = self.build_lite(project)
        data = self.root / "data"
        (data / "rootfs/usr").mkdir(parents=True)
        (data / "scripts").mkdir()
        for name in ("start.sh", "stop.sh", "status.sh", "term.sh", "idle-freezer.sh", "storage-guard.sh", "lan-proxy.sh"):
            (data / "scripts" / name).write_text("old paired protocol")
        output = self.install_lite(package, data, apply_scripts=True, apply_container=False)
        self.assertIn("跨层协同更新需要两步都确认", output)
        for name in ("start.sh", "stop.sh", "status.sh", "term.sh", "idle-freezer.sh", "storage-guard.sh", "lan-proxy.sh"):
            self.assertEqual("old paired protocol", (data / "scripts" / name).read_text())
        for name in ("block-guard.sh",):
            self.assertEqual((project / "magisk-module/scripts" / name).read_bytes(), (data / "scripts" / name).read_bytes())

    def test_lite_confirm_updates_all_base_scripts_without_container_patch(self):
        project = self.lite_project(with_update=False)
        # Obsolete lite-update/scripts must not replace the authoritative base scripts.
        payload = project / "lite-update"
        (payload / "scripts").mkdir(parents=True, exist_ok=True)
        (payload / "scripts/term.sh").write_text("obsolete wrong script")
        package = self.build_lite(project)
        with zipfile.ZipFile(package) as archive:
            names = archive.namelist()
            self.assertEqual((project / "magisk-module/scripts/term.sh").read_bytes(),
                             archive.read("scripts/term.sh"))
            self.assertIn("scripts/start.sh", names)
            self.assertFalse(any(".gitkeep" in name or "patches/" in name for name in names))
            self.assertFalse(any(n.startswith("rootfs-overlay/") for n in names))
        data = self.root / "data"
        (data / "rootfs/usr").mkdir(parents=True)
        (data / "scripts").mkdir()
        (data / "scripts/term.sh").write_text("old base script")
        (data / "scripts/user-script.sh").write_text("keep user script")
        sentinel = data / "rootfs/usr/existing"
        sentinel.write_text("unchanged container")
        self.install_lite(package, data)
        for script in (project / "magisk-module/scripts").glob("*.sh"):
            installed = data / "scripts" / script.name
            self.assertEqual(script.read_bytes(), installed.read_bytes())
            self.assertEqual(0o755, installed.stat().st_mode & 0o777)
        self.assertEqual("keep user script", (data / "scripts/user-script.sh").read_text())
        self.assertEqual("unchanged container", sentinel.read_text())
        self.assertFalse((data / "rootfs/root").exists())

    def test_log_layout_preserves_host_and_container_access_across_restarts(self):
        rootfs = self.root / "rootfs"
        run = self.root / "run"
        (rootfs / "root").mkdir(parents=True)
        run.mkdir()
        host_log = run / "dsh-web.log"
        container_log = rootfs / "root/dsh-web.log"
        host_log.write_text("previous log")
        container_log.symlink_to("/data/adb/dsha/run/dsh-web.log")
        source = (REPO / "scripts/start.sh").read_text()
        block = source.split("# 清空旧日志：", 1)[1].split("# 确保本机极速低功耗心跳", 1)[0]
        block = "# 清空旧日志：" + block
        env = dict(os.environ, ROOTFS=str(rootfs), RUN_DIR=str(run), LOG_FILE=str(host_log))
        for _ in range(2):
            result = subprocess.run(["bash", "-s"], input=block, env=env,
                                    capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            self.assertFalse(container_log.is_symlink())
            self.assertTrue(host_log.is_symlink())
            self.assertEqual(container_log.resolve(), host_log.resolve())
            self.assertEqual("", container_log.read_text())
            with host_log.open("a") as stream:
                stream.write("same log\n")
            self.assertEqual("same log\n", container_log.read_text())
        for name in ("idle-freezer.log", "lan-proxy.log"):
            h = run / name
            c = rootfs / "root/.dsh" / name
            self.assertTrue(h.is_symlink(), name)
            self.assertFalse(c.is_symlink(), name)
            self.assertEqual(c.resolve(), h.resolve())

    def test_helper_logs_migrate_and_reject_container_symlinks(self):
        rootfs = self.root / "rootfs"
        run = self.root / "run"
        dsh = rootfs / "root/.dsh"
        dsh.mkdir(parents=True)
        run.mkdir()
        host_log = run / "dsh-web.log"
        freezer_host = run / "idle-freezer.log"
        freezer_container = dsh / "idle-freezer.log"
        proxy_host = run / "lan-proxy.log"
        proxy_container = dsh / "lan-proxy.log"
        freezer_host.write_text("[OLD] host\n")
        freezer_container.write_text("[WAKE] container\n")
        proxy_host.write_text("legacy proxy\n")
        source = (REPO / "scripts/start.sh").read_text()
        block = "# 清空旧日志：" + source.split("# 清空旧日志：", 1)[1].split("# 确保本机极速低功耗心跳", 1)[0]
        env = dict(os.environ, ROOTFS=str(rootfs), RUN_DIR=str(run), LOG_FILE=str(host_log))
        result = subprocess.run(["bash", "-s"], input=block, env=env, capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertTrue(freezer_host.is_symlink())
        self.assertEqual("[OLD] host\n[WAKE] container\n", freezer_container.read_text())
        self.assertTrue(proxy_host.is_symlink())
        self.assertEqual("legacy proxy\n", proxy_container.read_text())
        # 再次启动不截断 idle-freezer.log
        result = subprocess.run(["bash", "-s"], input=block, env=env, capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual("[OLD] host\n[WAKE] container\n", freezer_container.read_text())
        # 容器内若被替换成软链接，不得跟随或覆盖目标
        victim = self.root / "victim"
        victim.write_text("keep")
        freezer_container.unlink()
        freezer_host.unlink()
        freezer_container.symlink_to(victim)
        freezer_host.write_text("should stay")
        result = subprocess.run(["bash", "-s"], input=block, env=env, capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual("keep", victim.read_text())
        self.assertFalse(freezer_host.is_symlink())
        self.assertEqual("should stay", freezer_host.read_text())

    def test_start_and_stop_support_cancel_during_startup(self):
        start_src = (REPO / "scripts/start.sh").read_text()
        stop_src = (REPO / "scripts/stop.sh").read_text()
        self.assertEqual(start_src, (REPO / "magisk-module/scripts/start.sh").read_text())
        self.assertEqual(stop_src, (REPO / "magisk-module/scripts/stop.sh").read_text())
        for marker in ('START_PID_FILE="$RUN_DIR/start.pid"', 'CANCEL_FILE="$RUN_DIR/start.cancel"',
                       'trap "abort_cancelled" TERM INT', 'echo "STATUS:CANCELLED"',
                       'NODE_PID_FILE_HOST="$ROOTFS/root/.dsh/.dsh-node.pid"'):
            self.assertIn(marker, start_src)
        for marker in ('START_PID_FILE="$RUN_DIR/start.pid"', 'CANCEL_FILE="$RUN_DIR/start.cancel"',
                       'NODE_PID_FILE="$ROOTFS/root/.dsh/.dsh-node.pid"', 'is_pid_matching'):
            self.assertIn(marker, stop_src)

        # Real subprocess test: stop.sh cancels an in-flight start.sh stub and removes cancel marker safely
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            run = root / "run"
            rootfs = root / "rootfs"
            dsh = rootfs / "root/.dsh"
            dsh.mkdir(parents=True)
            run.mkdir(parents=True)
            # Extract start.cancel / start.pid / NODE_PID_FILE logic and run stop.sh against live dummy start.sh
            fake_start = root / "start.sh"
            fake_start.write_text("#!/bin/sh\nsleep 30\n")
            fake_start.chmod(0o755)
            proc = subprocess.Popen(["/bin/sh", str(fake_start)])
            try:
                (run / "start.pid").write_text(str(proc.pid) + "\n")
                patched_stop = stop_src.replace('ROOTFS="/data/adb/dsha/rootfs"', f'ROOTFS="{rootfs}"')
                patched_stop = patched_stop.replace('RUN_DIR="/data/adb/dsha/run"', f'RUN_DIR="{run}"')
                patched_stop = patched_stop.replace('#!/system/bin/sh', '#!/bin/sh')
                patched_stop = patched_stop.replace('/data/adb/dsha/scripts/lan-proxy.sh', str(root / "no-lan.sh"))
                patched_stop = patched_stop.replace('/data/adb/dsha/scripts/idle-freezer.sh', str(root / "no-freezer.sh"))
                patched_stop = patched_stop.replace('/data/adb/dsha/scripts/storage-guard.sh', str(root / "no-storage.sh"))
                patched_stop = patched_stop.replace('pkill -9 -f "dsha-lan-proxy.js"', 'true')
                patched_stop = patched_stop.replace('am broadcast ', 'true ')
                res = subprocess.run(["/bin/sh", "-c", patched_stop], capture_output=True, text=True, timeout=15)
                self.assertEqual(res.returncode, 0, res.stderr)
                self.assertIn("STATUS:STOPPED", res.stdout)
                proc.wait(timeout=5)
                self.assertNotEqual(proc.poll(), None)
                self.assertFalse((run / "start.pid").exists())
                self.assertFalse((run / "start.cancel").exists())
                # Verify cancel checkpoint aborts cleanly when start.cancel exists
                helper_fn = start_src.split("cleanup_start_pid() {", 1)[1].split("# 1. 检查是否已经在运行", 1)[0]
                (run / "start.cancel").write_text("999\n")
                probe = "\n".join([
                    f'ROOTFS="{rootfs}"', f'RUN_DIR="{run}"',
                    'PID_FILE="$RUN_DIR/dsh.pid"', 'START_PID_FILE="$RUN_DIR/start.pid"',
                    'CANCEL_FILE="$RUN_DIR/start.cancel"', 'NODE_PID_FILE_HOST="$ROOTFS/root/.dsh/.dsh-node.pid"',
                    'PORT_FILE="$RUN_DIR/port"', 'SUPERVISOR_PID=""', 'NEW_PID=""', 'ABORTING_START=0',
                    "cleanup_start_pid() {" + helper_fn,
                ])
                res2 = subprocess.run(["/bin/sh", "-c", probe], capture_output=True, text=True, timeout=10)
                self.assertEqual(res2.returncode, 130, res2.stdout + res2.stderr)
                self.assertIn("STATUS:CANCELLED", res2.stdout)
                self.assertFalse((run / "start.pid").exists())
                self.assertFalse((run / "dsh.pid").exists())
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait(timeout=5)

    def test_start_emits_fail_events_for_non_plugin_exit_paths(self):
        source = (REPO / "scripts/start.sh").read_text()
        self.assertEqual(source, (REPO / "magisk-module/scripts/start.sh").read_text())
        self.assertIn('emit_step guards "配置安全环境与工具" fail', source)
        self.assertIn('emit_step patches "准备启动补丁与日志" fail', source)
        self.assertIn('emit_step node "启动 DSH 主进程" fail "无法保存本次启动模式"', source)
        self.assertIn('emit_step helpers "启动辅助服务" fail', source)

    def test_start_uses_friendly_guards_step_label(self):
        source = (REPO / "scripts/start.sh").read_text()
        self.assertEqual(source, (REPO / "magisk-module/scripts/start.sh").read_text())
        self.assertNotIn("生成安全守卫与工具包装", source)
        self.assertIn('emit_step guards "配置安全环境与工具" running', source)
        self.assertIn('emit_step guards "配置安全环境与工具" ok', source)

    def test_start_defers_background_cpuctl_until_ready_without_nice(self):
        source = (REPO / "scripts/start.sh").read_text()
        self.assertEqual(source, (REPO / "magisk-module/scripts/start.sh").read_text())
        launch_block = source.split("# 6. ", 1)[-1].split("# 7. 等待服务启动", 1)[0]
        self.assertNotIn("nice -n 10 /bin/sh /root/.dsh/dsha-node-supervisor.sh", launch_block)
        self.assertNotIn("/dev/cpuctl/background/cgroup.procs", launch_block)
        ready_idx = source.index("# 7. 等待服务启动")
        cpuctl_idx = source.index("/dev/cpuctl/background/cgroup.procs")
        started_idx = source.index('echo "STATUS:STARTED PID:$NEW_PID PORT:$PORT"')
        self.assertGreater(cpuctl_idx, ready_idx)
        self.assertLess(cpuctl_idx, started_idx)
        self.assertNotIn("renice", source)

    def test_export_preflight_leaves_official_dependency_layout_untouched(self):
        core = self.root / "official-dependencies"
        ignored = core / ".ignored_demo"
        ignored.mkdir(parents=True)
        (ignored / "package.json").write_text('{"name":"demo"}')
        original = core / "demo"
        original.symlink_to("unchanged-target")
        dependency = core / "other/node_modules/zod/index.js"
        dependency.parent.mkdir(parents=True)
        dependency.write_text("official dependency bytes")
        commands = self.root / "bin"
        commands.mkdir()
        dsh = commands / "dsh"
        dsh.write_text('#!/bin/sh\n[ "$1" = --version ] || exit 2\nprintf "fixture-version\\n"\n')
        dsh.chmod(0o755)
        source = (REPO / "tools/export-rootfs.sh").read_text()
        block = source.split('echo "==> 正在准备【公开发布纯净脱敏】打包..."', 1)[1]
        block = block.split("    # 1. 在临时 Stage", 1)[0]
        block = block.replace("/usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai", str(core))
        env = dict(os.environ, PATH=str(commands) + os.pathsep + os.environ["PATH"])
        result = subprocess.run(["bash", "-s"], input="set -euo pipefail\n" + block,
                                env=env, capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertTrue(original.is_symlink())
        self.assertEqual("unchanged-target", os.readlink(original))
        self.assertEqual('{"name":"demo"}', (ignored / "package.json").read_text())
        self.assertEqual("official dependency bytes", dependency.read_text())
        install_root = self.root / "install-root"
        install_core = install_root / "usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai"
        install_core.parent.mkdir(parents=True)
        install_core.symlink_to(core, target_is_directory=True)
        installer = (REPO / "magisk-module/customize.sh").read_text()
        install_block = installer.split("# 保留数据安装也执行通用迁移；这里始终保留用户插件和启用状态。\n", 1)[1]
        install_block = install_block.split("# 确保 rootfs 基础目录与挂载保护点结构正确", 1)[0]
        env = dict(os.environ, ROOTFS_DIR=str(install_root))
        result = subprocess.run(["bash", "-s"], input="set -euo pipefail\n" + install_block,
                                env=env, capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertTrue(original.is_symlink())
        self.assertEqual("unchanged-target", os.readlink(original))
        self.assertEqual('{"name":"demo"}', (ignored / "package.json").read_text())
        self.assertEqual("official dependency bytes", dependency.read_text())

        official_html = install_root / "usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/dsh-web-frontend/dist/index.html"
        official_html.parent.mkdir(parents=True)
        official_html.write_text("<html><head></head><body>official bytes</body></html>")
        startup = (REPO / "scripts/start.sh").read_text()
        bootstrap = startup.split("# 2.5 ", 1)[1].split("\n", 1)[1]
        bootstrap = bootstrap.split("# 3. 挂载原生虚拟文件系统", 1)[0]
        env = dict(os.environ, ROOTFS=str(install_root))
        result = subprocess.run(["bash", "-s"], input="set -euo pipefail\n" + bootstrap,
                                env=env, capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual("<html><head></head><body>official bytes</body></html>", official_html.read_text())

    def test_publishing_replaces_only_old_generated_parts(self):
        clone = self.root / "clone"
        target = clone / "rootfs"
        target.mkdir(parents=True)
        for suffix in ["00", "01", "02"]:
            (target / ("rootfs.tar.gz.part-" + suffix)).write_text("old part")
        (target / "keep.txt").write_text("unrelated file")
        stage = self.root / "stage"
        stage.mkdir()
        (stage / "rootfs.tar.gz.part-00").write_text("new only part")
        source = (REPO / "scripts/publish-rootfs-asset.sh").read_text()
        block = 'mkdir -p "$CLONE_DIR/rootfs"' + source.split('mkdir -p "$CLONE_DIR/rootfs"', 1)[1]
        block = block.split('cd "$CLONE_DIR"', 1)[0]
        env = dict(os.environ, CLONE_DIR=str(clone), STAGE_DIR=str(stage))
        result = subprocess.run(["bash", "-s"], input="set -euo pipefail\n" + block,
                                env=env, capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(["rootfs.tar.gz.part-00"], [p.name for p in target.glob("rootfs.tar.gz.part-*")])
        self.assertEqual("new only part", (target / "rootfs.tar.gz.part-00").read_text())
        self.assertEqual("unrelated file", (target / "keep.txt").read_text())

    def test_builtin_migration_uses_parent_stage_and_does_not_follow_stale_source_links(self):
        rootfs = self.root / "rootfs"
        home = rootfs / "root/.dsh"
        profile = home / "profiles/web/package.json"
        profile.parent.mkdir(parents=True)
        profile.write_text('{"dependencies":{},"dsh":{"profile":{"bundles":[]}}}')
        mobile = rootfs / "root/dsh-mobile-lite"
        stale = mobile / "src/client/effects/mobile-back-dispatcher.ts"
        stale.parent.mkdir(parents=True)
        stale.write_text("retired source")
        keep = stale.with_name("keep.ts")
        keep.write_text("unrelated source")
        protected = self.root / "protected/effects/mobile-back-dispatcher.js"
        protected.parent.mkdir(parents=True)
        protected.write_text("keep redirected source")
        (mobile / ".client-build").symlink_to(protected.parent.parent, target_is_directory=True)
        stage = self.root / "parent stage"
        engine = stage / "rootfs-overlay/root/.dsh/register-builtin-plugins.py"
        engine.parent.mkdir(parents=True)
        engine.write_text("# staged engine\n")
        # Historical migration remains testable without adding it back to the Lite installer.
        stage_init = "TMP_STAGE=" + shlex.quote(str(stage)) + "\nexport TMP_STAGE\n"
        command = stage_init + '\nexec sh "$1" "$2" "$3"\n'
        patch_path = REPO / "magisk-module/patches/patch-sync-builtin-single-source-and-bakein.sh"
        before_manifest = None
        for _ in range(2):
            result = subprocess.run(["sh", "-c", command, "fixture", str(patch_path),
                                     str(rootfs), str(self.root / "data")],
                                    capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            self.assertEqual(engine.read_bytes(), (home / engine.name).read_bytes())
            self.assertFalse(stale.exists())
            self.assertEqual("unrelated source", keep.read_text())
            self.assertEqual("keep redirected source", protected.read_text())
            if before_manifest is not None:
                self.assertEqual(before_manifest, profile.read_bytes())
            before_manifest = profile.read_bytes()


if __name__ == "__main__":
    unittest.main()
