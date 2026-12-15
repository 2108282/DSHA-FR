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
sys.path.insert(0, str(ASSETS))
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
        start = manager.index('private static String backupScript(')
        result_start = manager.index('public static final class BackupResult {')
        result_end = manager.index('public static BackupResult backupWithResult(', result_start)
        end = manager.index('\n    }', manager.index('private static String buildTarScript('))
        driver = cls.classes / 'Driver.java'
        driver.write_text('''import java.util.*;
import java.text.SimpleDateFormat;
import java.nio.file.*;
import com.deepseekharness.app.util.*;
class BuildConfig { static String VERSION_NAME = "test"; }
record HarnessController(Path dir) {
    String readAsset(String name) throws java.io.IOException { return Files.readString(dir.resolve(name)); }
}
class Driver {
    public static void main(String[] args) throws Exception {
        if (args[0].equals("warning")) {
            System.out.print(new BackupResult("test", args[1]).remoteLoginUnfiltered);
            return;
        }
        Path asset = Path.of(args[1]);
        String script = backupScript(new HarnessController(asset.getParent()), asset.getFileName().toString());
        if (args[0].equals("restore")) System.out.print(script);
        else System.out.print(buildTarScript(BackupScope.fromId(args[0]), args.length > 2, "", false,
            "0.3.0-rc.1", script));
    }
''' + manager[result_start:result_end] + manager[start:end] + '\n    }\n}\n')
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

    @staticmethod
    def credential_fixture(label):
        return {
            'version': 1,
            'refs': {'EXAMPLE_REF': 'keep-value'},
            'records': {key: {'kind': 'grant', 'payload': {'marker': label + str(i)}}
                        for i, key in enumerate([
                            'client-connection/browser-session',
                            'client-remote-connection/browser-session',
                            'host-authentication-token/device-credentials-' + 'a' * 64,
                            'client-remote-connection/device-credentials-' + 'b' * 64,
                        ])},
        }

    def credentials_backup(self, source, include_key=False):
        args = ['java', '-cp', self.classes, 'Driver', 'full', ASSETS / 'backup-prepare.py']
        if include_key:
            args.append('includeKey')
        script = subprocess.check_output(args, text=True)
        script = script.replace('/root', str(source)).replace('/sdcard', str(self.base / 'sdcard'))
        return subprocess.run(['bash', '-c', script], cwd=source, capture_output=True, text=True)

    def test_export_filters_both_login_providers_only(self):
        source = self.base / 'source'
        store = source / '.dsh/.credentials.yaml'
        fixture = self.credential_fixture('remote-only-')
        fixture['records']['deepseek-account/login'] = {'kind': 'grant', 'payload': 'keep-account'}
        fixture['records']['another-plugin/browser-session'] = {'kind': 'grant', 'payload': 'keep-plugin'}
        write_json(store, fixture)
        original = store.read_bytes()
        (store.parent / '.credentials.yaml.123456789abc.tmp').write_bytes(original)
        for include_key in (False, True):
            with self.subTest(include_key=include_key):
                result = self.credentials_backup(source, include_key)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertNotIn('DSHA_REMOTE_LOGIN_UNFILTERED', result.stdout)
                self.assertEqual(store.read_bytes(), original)
                with tarfile.open(source / '.dsha-backup.tar.gz') as tar:
                    manifest = json.load(tar.extractfile('.dsha-backup-manifest.json'))
                    self.assertEqual(manifest['remoteLoginFilter'], 'filtered')
                    entries = [m for m in tar if m.isfile() and '.credentials.yaml' in m.name]
                    self.assertEqual(len(entries), 1)
                    self.assertEqual(entries[0].mode & 0o777, 0o600)
                    for member in tar.getmembers():
                        if member.isfile():
                            self.assertNotIn(b'remote-only-', tar.extractfile(member).read())
                    text = tar.extractfile(entries[0]).read().decode()
                    for marker in ('keep-account', 'keep-plugin', 'keep-value'):
                        self.assertIn(marker, text)
                    for key in self.credential_fixture('')['records']:
                        self.assertNotIn(key, text)

    def test_restore_legacy_credentials_keeps_local_logins(self):
        store = self.root / '.dsh/.credentials.yaml'
        write_json(store, self.credential_fixture('device-local-'))
        incoming = self.credential_fixture('do-not-import-')
        incoming['records']['other/plugin'] = {'kind': 'grant', 'payload': 'restore-plugin'}
        write_json(self.stage / '.dsh/.credentials.yaml', incoming)
        write_json(self.stage / '.dsha-pub/.credentials.yaml', incoming)
        self.assertIn('RESTORE_DSH_COMMITTED', self.merge('full'))
        text = store.read_text()
        self.assertNotIn('do-not-import-', text)
        for i in range(4):
            self.assertIn('device-local-' + str(i), text)
        self.assertIn('restore-plugin', text)
        self.assertEqual(store.stat().st_mode & 0o777, 0o600)

    def test_restore_on_new_device_has_no_old_login(self):
        write_json(self.stage / '.dsh/.credentials.yaml', self.credential_fixture('old-device-'))
        self.assertIn('RESTORE_DSH_COMMITTED', self.merge('full'))
        text = (self.root / '.dsh/.credentials.yaml').read_text()
        self.assertNotIn('old-device-', text)
        self.assertIn('keep-value', text)

    def test_no_incoming_store_keeps_local_logins(self):
        store = self.root / '.dsh/.credentials.yaml'
        write_json(store, self.credential_fixture('device-local-'))
        write_json(self.stage / '.dsh/settings.yaml', {})
        self.assertIn('RESTORE_DSH_COMMITTED', self.merge('full'))
        self.assertIn('device-local-', store.read_text())

    def test_bad_store_export_original_and_warn(self):
        source = self.base / 'source'
        store = source / '.dsh/.credentials.yaml'
        store.parent.mkdir(parents=True)
        latest = self.base / 'sdcard/Download/DSHA/DSHA-backup-latest.tar.gz'
        latest.parent.mkdir(parents=True)
        latest.write_bytes(b'previous')
        for invalid in ('version: 1\nrecords: [private-test-data', 'version: 99\nrecords: {}',
                        'version: 1\nrecords: {}\nrecords: {}'):
            store.write_text(invalid)
            result = self.credentials_backup(source)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn('DSHA_REMOTE_LOGIN_UNFILTERED', result.stdout)
            warning = subprocess.check_output(['java', '-cp', self.classes, 'Driver', 'warning',
                                               result.stdout], text=True)
            self.assertEqual(warning, 'true')
            self.assertNotIn('private-test-data', result.stdout + result.stderr)
            with tarfile.open(latest) as tar:
                entries = [m for m in tar if m.isfile() and '.credentials.yaml' in m.name]
                self.assertEqual(len(entries), 1)
                self.assertEqual(tar.extractfile(entries[0]).read(), invalid.encode())
                self.assertEqual(entries[0].mode & 0o777, 0o600)
                manifest = json.load(tar.extractfile('.dsha-backup-manifest.json'))
                self.assertEqual(manifest['remoteLoginFilter'], 'unfiltered')
            self.assertFalse(list(source.glob('.dsha-plugin-stage.*')))
        write_json(store, self.credential_fixture('fixed-'))
        normal = self.credentials_backup(source)
        self.assertEqual(normal.returncode, 0, normal.stderr)
        self.assertNotIn('DSHA_REMOTE_LOGIN_UNFILTERED', normal.stdout)

    def test_injected_restore_script(self):
        script = subprocess.check_output(['java', '-cp', self.classes, 'Driver', 'restore',
                                          ASSETS / 'restore-merge.py'], text=True)
        self.assertNotIn('from backup_credentials import', script)
        self.assertLess(len(script.encode()) * 4 // 3, 125000)
        write_json(self.stage / '.dsh/.credentials.yaml', self.credential_fixture('legacy-'))
        code = script.split('if __name__ == "__main__":')[0]
        code += '\nassert restore_dsh(sys.argv[1], sys.argv[2])\n'
        subprocess.run([sys.executable, '-I', '-', self.stage, self.root], input=code,
                       cwd=self.base, check=True, text=True, capture_output=True)
        self.assertNotIn('legacy-', (self.root / '.dsh/.credentials.yaml').read_text())

    def test_bad_restore_preserves_live_store(self):
        store = self.root / '.dsh/.credentials.yaml'
        write_json(store, self.credential_fixture('unchanged-'))
        before = store.read_bytes()
        write_json(self.stage / '.dsh/.credentials.yaml', {'version': 1, 'records': ['invalid']})
        report = self.merge('full')
        self.assertNotIn('RESTORE_DSH_COMMITTED', report)
        self.assertIn('RESTORE_DSH_NOT_COMMITTED', report)
        self.assertEqual(store.read_bytes(), before)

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
