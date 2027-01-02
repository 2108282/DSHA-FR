#!/usr/bin/env python3
"""Exercise synchronization only inside disposable repository fixtures.

No lifecycle script is executed. The fixture contains only this tool and the
eight source scripts, deliberately excluding an APK checkout and device files.
"""
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[1]
BASE_SCRIPTS = ('start.sh', 'stop.sh', 'status.sh', 'term.sh', 'lan-proxy.sh',
                'idle-freezer.sh', 'block-guard.sh', 'storage-guard.sh')
COMMANDS = 'rm rmdir unlink truncate find dd mkfs mkfs.ext4 mkfs.vfat fdisk reboot shutdown halt poweroff wipe mv adb'.split()


class ScriptSyncTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix='dsha-script-sync-')
        self.addCleanup(self.tmp.cleanup)
        self.repo = Path(self.tmp.name)
        (self.repo / 'tools').mkdir()
        (self.repo / 'scripts').mkdir()
        self.tool = self.repo / 'tools/sync-terminal-guard.py'
        shutil.copy2(REPO / 'tools/sync-terminal-guard.py', self.tool)
        for name in BASE_SCRIPTS:
            shutil.copy2(REPO / 'scripts' / name, self.repo / 'scripts' / name)
        self.expected = {'magisk-module/scripts/' + name for name in BASE_SCRIPTS}
        overlay = 'rootfs-overlay/root/'
        self.expected.update(overlay + name for name in ('dsh-confirm.sh', 'dsh-guard-policy.sh', 'dsh-guard.sh'))
        self.expected.update(overlay + 'dsh-bin/' + name for name in COMMANDS + ['.version'])

    def run_sync(self, *args, success=True):
        env = dict(os.environ, PYTHONDONTWRITEBYTECODE='1', BASH_ENV='')
        result = subprocess.run([sys.executable, '-B', str(self.tool), *args],
                                cwd=self.repo, env=env, capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode == 0, success, result.stdout + result.stderr)
        return result

    def snapshot(self):
        # Include directories and timestamps to catch mkdir/chmod/write side effects.
        return {str(path.relative_to(self.repo)): (
            stat.S_IMODE(path.stat().st_mode), path.stat().st_mtime_ns, path.stat().st_ctime_ns,
            path.read_bytes() if path.is_file() else None)
            for path in [self.repo, *self.repo.rglob('*')]}

    def assert_generated(self):
        actual = {str(path.relative_to(self.repo)) for directory in ('magisk-module', 'rootfs-overlay')
                  for path in (self.repo / directory).rglob('*') if path.is_file()}
        self.assertEqual(actual, self.expected)
        for name in BASE_SCRIPTS:
            source = self.repo / 'scripts' / name
            mirror = self.repo / 'magisk-module/scripts' / name
            self.assertEqual(mirror.read_bytes(), source.read_bytes())
            self.assertEqual(stat.S_IMODE(mirror.stat().st_mode), stat.S_IMODE(source.stat().st_mode))
        text = (self.repo / 'scripts/start.sh').read_text()
        markers = {
            'dsh-confirm.sh': 'CONFIRM_EOF',
            'dsh-guard-policy.sh': 'POLICY_EOF',
            'dsh-guard.sh': 'GUARD_EOF',
        }
        for command in COMMANDS:
            marker = {'rm': 'RM_WRAPPER_EOF', 'find': 'FIND_WRAPPER_EOF', 'adb': 'ADB_WRAPPER_EOF'}.get(command, 'WRAPPER_EOF')
            markers['dsh-bin/' + command] = marker
        for name, marker in markers.items():
            body = text.split("<< '" + marker + "'", 1)[1].split('\n', 1)[1].split('\n' + marker, 1)[0] + '\n'
            self.assertEqual((self.repo / 'rootfs-overlay/root' / name).read_text(), body)
        version = re.search(r'^echo ([0-9]+) > "\$DSH_BIN/\.version"$', text, re.M).group(1)
        self.assertEqual((self.repo / 'rootfs-overlay/root/dsh-bin/.version').read_text(), version + '\n')
        for relative in self.expected:
            if relative.startswith('rootfs-overlay/'):
                self.assertEqual(stat.S_IMODE((self.repo / relative).stat().st_mode),
                                 0o644 if relative.endswith('/.version') else 0o755)

    def test_missing_tree_check_is_read_only_and_generation_is_idempotent(self):
        before = self.snapshot()
        result = self.run_sync('--check', success=False)
        for relative in self.expected:
            self.assertIn(relative, result.stderr)
        self.assertEqual(self.snapshot(), before)
        self.run_sync()
        self.assert_generated()
        generated = self.snapshot()
        self.run_sync('--check')
        self.assertEqual(self.snapshot(), generated)
        self.run_sync()
        self.assertEqual(self.snapshot(), generated)

    def test_each_expected_output_content_mismatch_is_read_only(self):
        self.run_sync()
        for relative in sorted(self.expected):
            with self.subTest(output=relative):
                path = self.repo / relative
                path.write_bytes(path.read_bytes() + b'\n# fixture mismatch\n')
                before = self.snapshot()
                result = self.run_sync('--check', success=False)
                self.assertIn(relative, result.stderr)
                self.assertEqual(self.snapshot(), before)
                self.run_sync()
                self.assert_generated()

    def test_each_expected_output_missing_or_wrong_mode_is_read_only(self):
        self.run_sync()
        for relative in sorted(self.expected):
            for damage in ('missing', 'mode'):
                with self.subTest(output=relative, damage=damage):
                    path = self.repo / relative
                    if damage == 'missing':
                        path.unlink()  # Only a known output inside this temporary fixture.
                    else:
                        path.chmod(stat.S_IMODE(path.stat().st_mode) ^ stat.S_IXUSR)
                    before = self.snapshot()
                    result = self.run_sync('--check', success=False)
                    self.assertIn(relative, result.stderr)
                    self.assertEqual(self.snapshot(), before)
                    self.run_sync()
                    self.assert_generated()

    def test_source_edits_propagate_without_editing_any_mirror(self):
        self.run_sync()
        for name in BASE_SCRIPTS:
            path = self.repo / 'scripts' / name
            path.write_bytes(path.read_bytes() + b'\n# source fixture edit\n')
        start = self.repo / 'scripts/start.sh'
        text = start.read_text()
        text = text.replace("# 只负责传输审批；", "# fixture client edit\n# 只负责传输审批；", 1)
        text = re.sub(r'^echo ([0-9]+)( > "\$DSH_BIN/\.version")$',
                      lambda match: 'echo ' + str(int(match[1]) + 1) + match[2], text, flags=re.M)
        start.write_text(text)
        before = self.snapshot()
        self.run_sync('--check', success=False)
        self.assertEqual(self.snapshot(), before)
        self.run_sync()
        self.assert_generated()
        self.assertIn('# fixture client edit', (self.repo / 'rootfs-overlay/root/dsh-confirm.sh').read_text())
        self.run_sync('--check')

    def test_invalid_sources_fail_before_any_output_is_written(self):
        self.run_sync()
        start = self.repo / 'scripts/start.sh'
        original = start.read_text()
        version_line = re.search(r'^echo [0-9]+ > "\$DSH_BIN/\.version"$', original, re.M).group(0)
        broken_sources = [
            original.replace('\nCONFIRM_EOF\n', '\nBROKEN_EOF\n', 1),
            original + "\ncat << 'CONFIRM_EOF'\nignored\nCONFIRM_EOF\n",
            original.replace(version_line, '# missing version', 1),
            original + '\n' + version_line + '\n',
            original.replace('for C in rmdir ', 'for C in ../escape ', 1),
            original.replace('for C in rmdir ', 'for C in rmdir rmdir ', 1),
        ]
        for text in broken_sources:
            with self.subTest(source=text[-80:]):
                start.write_text(text)
                output = self.repo / 'magisk-module/scripts/stop.sh'
                output.write_text('must not be repaired on validation failure')
                before = self.snapshot()
                self.run_sync(success=False)
                self.assertEqual(self.snapshot(), before)
                self.run_sync('--check', success=False)
                self.assertEqual(self.snapshot(), before)
        start.write_text(original)
        (self.repo / 'scripts/storage-guard.sh').unlink()
        before = self.snapshot()
        self.run_sync(success=False)
        self.assertEqual(self.snapshot(), before)


if __name__ == '__main__':
    unittest.main(verbosity=2)
