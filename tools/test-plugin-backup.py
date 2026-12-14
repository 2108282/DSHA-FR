#!/usr/bin/env python3
"""Run the APK's tar command and Python restore against isolated fixture directories."""
import contextlib
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest
from unittest.mock import patch

MAIN = Path(__file__).resolve().parents[1] / 'app/src/main'
JAVA = MAIN / 'java/com/deepseekharness/app'
ASSETS = MAIN / 'assets'
spec = importlib.util.spec_from_file_location('restore', ASSETS / 'restore-merge.py')
restore = importlib.util.module_from_spec(spec)
spec.loader.exec_module(restore)


def write_json(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data))


def plugin(path, name, version='1.0.0'):
    write_json(path / 'package.json', dict(name=name, version=version, dsh={'bundle': {'patch': 'dist/entry.yml'}}))
    (path / 'dist').mkdir()
    (path / 'dist/entry.yml').write_text('[]')


class PluginBackup(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # Compile only the platform-independent command generator. No Android SDK or APK build.
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.classes = Path(tmp.name)
        manager = (JAVA / 'BackupManager.java').read_text()
        start = manager.index('private static String coreVersion(')
        end = manager.index('\n    }', manager.index('private static String buildTarScript('))
        driver = cls.classes / 'Driver.java'
        driver.write_text('''import java.util.*;
import java.text.SimpleDateFormat;
import java.nio.file.*;
import com.deepseekharness.app.util.*;
class BuildConfig { static String VERSION_NAME = "test"; }
class Driver {
    public static void main(String[] args) throws Exception {
        System.out.print(buildTarScript(BackupScope.fromId(args[0]), false, "", false,
            "0.3.0-rc.1", Files.readString(Path.of(args[1]))));
    }
''' + manager[start:end] + '\n    }\n}\n')
        subprocess.run(['javac', '--release', '17', '-d', cls.classes, driver,
                        JAVA / 'util/BackupScope.java', JAVA / 'util/ShellQuote.java'], check=True)

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name)
        self.root = self.base / 'root'
        self.stage = self.base / 'stage'
        self.stage.mkdir()
        self.root.mkdir()
        self.profile = self.stage / '.dsh/profiles/web'

    def merge(self, scope):
        out = io.StringIO()
        with patch.object(sys, 'argv', ['restore', '--stage', str(self.stage), '--root', str(self.root), '--scope', scope]), \
                patch.object(restore, 'GLOBAL_NM', ()), patch.object(restore, 'heal_plugin_links'), \
                patch.object(restore, 'sync_agents_skills'), contextlib.redirect_stdout(out):
            self.assertEqual(restore.main(), 0)
        return out.getvalue()

    def roundtrip(self, scope):
        source = self.base / 'source'
        dsh = source / '.dsh'
        prof = dsh / 'profiles/web'
        plugin(source / 'linked', '@test/linked')
        plugin(source / 'packed', 'packed', '2.0.0')
        plugin(dsh / 'plugin-src/retired', 'retired')
        plugin(prof / 'node_modules/disabled', 'disabled')
        (prof / 'node_modules/disabled.disabled').touch()
        (source / 'linked/.env').write_text('fixture')
        write_json(dsh / 'plugin-sources.json', {'packed': 'test', 'retired': 'old'})
        write_json(dsh / 'plugin-history/old/state.json', {'name': 'packed'})
        (dsh / 'plugin-archives').mkdir()
        (dsh / 'plugin-archives/old.tgz').write_bytes(b'old')
        with tarfile.open(source / 'external.tgz', 'w:gz') as tar:
            tar.add(source / 'packed', 'package')
        digest = hashlib.sha256((source / 'external.tgz').read_bytes()).hexdigest()
        deps = {'packed': 'file:../../../external.tgz', '@test/linked': 'link:' + str(source / 'linked')}
        write_json(prof / 'package.json', dict(dependencies=deps, optionalDependencies={'disabled': '1.0.0'},
                                              dsh={'profile': {'bundles': list(deps)}}))
        script = subprocess.check_output(['java', '-cp', self.classes, 'Driver', scope,
                                          ASSETS / 'backup-prepare.py'], text=True)
        script = script.replace('/root', str(source)).replace('/sdcard', str(self.base / 'sdcard'))
        subprocess.run(['bash', '-c', script], cwd=source, check=True, stdout=subprocess.PIPE)
        self.assertFalse(list(source.glob('.dsha-plugin-stage.*')))
        self.assertTrue((dsh / 'plugin-archives/old.tgz').exists())
        with tarfile.open(source / '.dsha-backup.tar.gz') as tar:
            tar.extractall(self.stage, filter='data')
        saved = self.stage / '.dsh'
        self.assertEqual([f.name for f in (saved / 'plugin-archives').iterdir()], [digest + '.tgz'])
        self.assertFalse((saved / 'plugin-history').exists())
        self.assertFalse((saved / 'plugin-src/retired').exists())
        self.assertFalse((saved / 'plugin-src/@test/linked/.env').exists())
        self.assertEqual(json.loads((saved / 'plugin-sources.json').read_text()), {'packed': 'test'})
        manifest = json.loads((self.stage / '.dsha-backup-manifest.json').read_text())
        self.assertEqual(manifest['scope'], scope)
        self.assertFalse(manifest['includeSshKey'])
        self.assertEqual(manifest['pluginSnapshot']['web']['packed']['version'], '2.0.0')
        self.assertFalse(manifest['pluginSnapshot']['web']['disabled']['enabled'])
        self.assertEqual(manifest['pluginSnapshot']['web']['disabled']['version'], '1.0.0')
        source.rename(self.base / 'unavailable')
        plugin(source / 'linked', '@test/linked', '0.1.0')
        write_json(self.root / '.dsh/sessions/keep.json', {})
        rollback = self.root / '.dsh/plugin-archives/local-rollback.tgz'
        rollback.parent.mkdir()
        rollback.write_bytes(b'local-only')
        result = self.merge(scope)
        self.assertIn('RESTORE_OK', result, result)
        dest = self.root / '.dsh/profiles/web'
        after = json.loads((dest / 'package.json').read_text())
        self.assertEqual(after['dsh']['profile']['bundles'], list(deps))
        self.assertEqual(after['optionalDependencies'], {'disabled': '1.0.0'})
        self.assertEqual(json.loads((dest / 'node_modules/@test/linked/package.json').read_text())['version'], '1.0.0')
        self.assertTrue((dest / 'node_modules/disabled.disabled').exists())
        for name in [*deps, 'disabled']:
            self.assertTrue((dest / 'node_modules' / name / 'dist/entry.yml').exists())
        if scope == 'plugins':
            self.assertTrue((self.root / '.dsh/sessions/keep.json').exists())
            self.assertEqual(rollback.read_bytes(), b'local-only')

    def test_plugins(self):
        self.roundtrip('plugins')

    def test_full(self):
        self.roundtrip('full')

    def test_legacy_workspace_before_validation(self):
        workspace = self.root / 'workspaces/project'
        plugin(self.stage / '.dsha-workspaces/id/demo', 'demo')
        write_json(self.stage / '.dsha-workspaces/meta.json', {'id': {'orig_path': str(workspace)}})
        deps = {'demo': 'link:' + str(workspace / 'demo')}
        write_json(self.profile / 'package.json', dict(dependencies=deps, dsh={'profile': {'bundles': ['demo']}}))
        self.assertIn('RESTORE_OK', self.merge('full'))
        dest = self.root / '.dsh/profiles/web'
        self.assertEqual((dest / 'node_modules/demo').resolve(), workspace / 'demo')
        self.assertEqual(json.loads((dest / 'package.json').read_text())['dependencies'], deps)

    def test_broken_archive_preserves_registration_and_existing_package(self):
        deps = {'good': 'file:broken.tgz', 'missing': 'link:missing'}
        plugin(self.profile / 'node_modules/good', 'good')
        (self.profile / 'broken.tgz').write_bytes(b'broken')
        write_json(self.profile / 'package.json', dict(dependencies=deps, dsh={'profile': {'bundles': list(deps)}}))
        self.assertIn('RESTORE_PARTIAL', self.merge('plugins'))
        after = json.loads((self.root / '.dsh/profiles/web/package.json').read_text())
        self.assertEqual(after['dependencies'], deps)
        self.assertEqual(after['dsh']['profile']['bundles'], ['good'])

    def test_heal_preserves_current_package(self):
        current = self.root / 'node_modules/packed'
        plugin(current, 'packed', '2.0.0')
        restore._force_symlink(str(self.root / 'old'), str(current))
        self.assertEqual(json.loads((current / 'package.json').read_text())['version'], '2.0.0')

    def test_missing_archive_and_entity_abort_before_export(self):
        source = self.base / 'source'
        write_json(source / '.dsh/profiles/web/package.json', {'dependencies': {'absent': 'file:gone.tgz'}})
        script = subprocess.check_output(['java', '-cp', self.classes, 'Driver', 'plugins',
                                          ASSETS / 'backup-prepare.py'], text=True)
        script = script.replace('/root', str(source)).replace('/sdcard', str(self.base / 'sdcard'))
        run = subprocess.run(['bash', '-c', script], cwd=source, capture_output=True, text=True)
        self.assertNotEqual(run.returncode, 0)
        self.assertIn('absent', run.stderr)
        self.assertFalse((source / '.dsha-backup.tar.gz').exists())
        self.assertFalse(list(source.glob('.dsha-plugin-stage.*')))

    def test_tar_skipped_file_keeps_last_backup(self):
        source = self.base / 'source'
        plugin(source / 'linked', 'demo')
        write_json(source / '.dsh/profiles/web/package.json', {'dependencies': {'demo': 'link:../../../linked'}})
        latest = self.base / 'sdcard/Download/DSHA/DSHA-plugins-latest.tar.gz'
        latest.parent.mkdir(parents=True)
        latest.write_bytes(b'previous')
        script = subprocess.check_output(['java', '-cp', self.classes, 'Driver', 'plugins',
                                          ASSETS / 'backup-prepare.py'], text=True)
        script = script.replace('/root', str(source)).replace('/sdcard', str(self.base / 'sdcard'))
        script = script.replace('--ignore-failed-read', '--exclude=entry.yml --ignore-failed-read')
        run = subprocess.run(['bash', '-c', script], cwd=source, capture_output=True, text=True)
        self.assertNotEqual(run.returncode, 0)
        self.assertIn('entry.yml', run.stderr)
        self.assertEqual(latest.read_bytes(), b'previous')


if __name__ == '__main__':
    unittest.main()
