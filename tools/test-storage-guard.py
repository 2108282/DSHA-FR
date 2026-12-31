#!/usr/bin/env python3
"""Unit tests for scripts/storage-guard.sh state machine using isolated mock mount/umount/stat."""
import os
from pathlib import Path
import stat
import subprocess
import tempfile
import threading
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / 'scripts/storage-guard.sh'


def make_executable(path: Path, content: str) -> None:
    path.write_text(content, encoding='utf-8')
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


class StorageGuardHarness:
    def __init__(self, tmp: Path):
        self.tmp = tmp
        self.rootfs = tmp / 'rootfs'
        self.run_dir = tmp / 'run'
        self.host_storage = tmp / 'host_sdcard'
        self.proc_mounts = tmp / 'proc_mounts'
        self.mono_file = tmp / 'mono_uptime'
        self.busy_flag = tmp / 'busy_flag'
        self.umount_log = tmp / 'umount.log'
        self.bin_dir = tmp / 'bin'

        (self.host_storage / 'Download/DSHA').mkdir(parents=True)
        (self.rootfs / 'root').mkdir(parents=True)
        self.run_dir.mkdir(parents=True)
        self.bin_dir.mkdir(parents=True)
        self.proc_mounts.write_text('', encoding='utf-8')
        self.set_mono(1000)
        self.mode = ''

        self.mount_bin = self.bin_dir / 'mock-mount'
        self.umount_bin = self.bin_dir / 'mock-umount'
        self.stat_bin = self.bin_dir / 'mock-stat'

        make_executable(self.mount_bin, f'''#!/usr/bin/env python3
import os, sys
mounts_file = os.environ["MOCK_PROC_MOUNTS"]
args = sys.argv[1:]
if "-t" in args and "tmpfs" in args:
    src = args[-2]
    dst = args[-1].rstrip("/")
    line = f"{{src}} {{dst}} tmpfs ro,mode=000 0 0\\n"
elif "-o" in args and "bind" in args:
    src = args[-2].rstrip("/")
    if src.endswith('/Download/DSHA'):
        if os.environ['MOCK_MODE'] == 'base_error': sys.exit(1)
        if '/storage/emulated/0/' in args[-1]:
            if os.environ['MOCK_MODE'] == 'second_error': sys.exit(1)
            if os.environ['MOCK_MODE'] == 'second_noop': sys.exit(0)
    if src == os.environ['DSHA_HOST_STORAGE']:
        if os.environ['MOCK_MODE'] == 'bind_error': sys.exit(1)
        if os.environ['MOCK_MODE'] == 'bind_noop': sys.exit(0)
    dst = args[-1].rstrip("/")
    line = f"{{src}} {{dst}} ext4 rw 0 0\\n"
else:
    sys.exit(2)
with open(mounts_file, "a", encoding="utf-8") as f:
    f.write(line)
''')

        make_executable(self.umount_bin, f'''#!/usr/bin/env python3
import os, sys
mounts_file = os.environ["MOCK_PROC_MOUNTS"]
busy_flag = os.environ["MOCK_BUSY_FLAG"]
log_file = os.environ["MOCK_UMOUNT_LOG"]
args = sys.argv[1:]
lazy = False
if args and args[0] == "-l":
    lazy = True
    args = args[1:]
target = args[-1].rstrip("/")
with open(log_file, "a", encoding="utf-8") as lf:
    lf.write(("LAZY " if lazy else "NORMAL ") + target + "\\n")

with open(mounts_file, "r", encoding="utf-8") as f:
    lines = f.readlines()

idx = None
for i in range(len(lines) - 1, -1, -1):
    parts = lines[i].split()
    if len(parts) >= 2 and parts[1].rstrip("/") == target:
        idx = i
        break

if idx is None:
    sys.exit(1)

source = lines[idx].split()[0]
if lazy and os.environ['MOCK_MODE'] == 'lazy_error': sys.exit(1)
if os.path.exists(busy_flag) and not lazy and source != "dsha_storage_guard":
    sys.exit(1)

del lines[idx]
with open(mounts_file, "w", encoding="utf-8") as f:
    f.writelines(lines)
''')

        make_executable(self.stat_bin, f'''#!/usr/bin/env python3
import os, sys
mounts_file = os.environ["MOCK_PROC_MOUNTS"]
host_storage = os.environ["DSHA_HOST_STORAGE"].rstrip("/")
target = sys.argv[-1].rstrip("/")
if target == host_storage or target == host_storage + "/Download/DSHA":
    print("100")
    sys.exit(0)
with open(mounts_file, "r", encoding="utf-8") as f:
    for line in reversed(f.readlines()):
        parts = line.split()
        if len(parts) >= 2 and parts[1].rstrip("/") == target:
            if parts[0] != "dsha_storage_guard":
                if (os.environ['MOCK_MODE'] == 'wrong_inode' and '%d:%i' in sys.argv
                        and '/storage/emulated/0/' in target):
                    print('100:2')
                    sys.exit(0)
                print("100")
                sys.exit(0)
            else:
                print("300")
                sys.exit(0)
print("200")
''')

    def set_mono(self, seconds: int) -> None:
        self.mono_file.write_text(f'{seconds}.00 0.00\n', encoding='utf-8')

    def set_busy(self, busy: bool) -> None:
        if busy:
            self.busy_flag.write_text('1', encoding='utf-8')
        elif self.busy_flag.exists():
            self.busy_flag.unlink()

    def env(self) -> dict:
        # Do not inherit runtime overrides or shell wrappers from the calling environment.
        env = {'PATH': f'{self.bin_dir}:/usr/bin:/bin', 'LC_ALL': 'C.UTF-8'}
        env.update({
            'DSHA_ROOTFS': str(self.rootfs),
            'DSHA_RUN_DIR': str(self.run_dir),
            'DSHA_HOST_STORAGE': str(self.host_storage),
            'DSHA_PROC_MOUNTS': str(self.proc_mounts),
            'DSHA_MONO_UPTIME_FILE': str(self.mono_file),
            'DSHA_MOUNT_BIN': str(self.mount_bin),
            'DSHA_UMOUNT_BIN': str(self.umount_bin),
            'DSHA_STAT_BIN': str(self.stat_bin),
            'MOCK_MODE': self.mode,
            'DSHA_STORAGE_RETRY_SEC': '30',
            'DSHA_STORAGE_WATCH_SPAWN': '0',
            'DSHA_STORAGE_GUARD_SCRIPT': str(SCRIPT),
            'MOCK_PROC_MOUNTS': str(self.proc_mounts),
            'MOCK_BUSY_FLAG': str(self.busy_flag),
            'MOCK_UMOUNT_LOG': str(self.umount_log),
        })
        return env

    def run(self, *args: str, check: bool = True) -> dict:
        res = subprocess.run(
            ['/bin/sh', str(SCRIPT), *args],
            env=self.env(),
            capture_output=True,
            text=True,
            timeout=15,
        )
        if check and res.returncode != 0:
            raise AssertionError(f'storage-guard {args} failed ({res.returncode}): {res.stdout}\n{res.stderr}')
        parsed = {'_rc': res.returncode, '_stdout': res.stdout, '_stderr': res.stderr}
        for line in res.stdout.splitlines():
            if '=' in line:
                k, v = line.split('=', 1)
                parsed[k.strip()] = v.strip()
        return parsed

    def mounts_text(self) -> str:
        return self.proc_mounts.read_text(encoding='utf-8')

    def umount_log_text(self) -> str:
        return self.umount_log.read_text(encoding='utf-8') if self.umount_log.exists() else ''


class StorageGuardTest(unittest.TestCase):
    def test_init_base_only_mounts_dsha_and_installs_empty_dir_guard(self):
        with tempfile.TemporaryDirectory() as td:
            h = StorageGuardHarness(Path(td))
            st = h.run('init-base')
            self.assertEqual(st['STATE'], 'BASE')
            self.assertEqual(st['GLOBAL_ENABLED'], '0')
            self.assertEqual(st['MOUNTED'], '0')
            self.assertEqual(st['PATH'], '/mnt/手机存储')
            self.assertEqual(st['BASE_PATH'], '/sdcard/Download/DSHA')

            mounts = h.mounts_text()
            self.assertIn(str(h.rootfs / 'sdcard/Download/DSHA'), mounts)
            self.assertIn(str(h.rootfs / 'storage/emulated/0/Download/DSHA'), mounts)
            self.assertIn(f'dsha_storage_guard {h.rootfs}/mnt/手机存储 tmpfs', mounts)
            # Parent /sdcard must NOT be bind-mounted
            for line in mounts.splitlines():
                parts = line.split()
                self.assertNotEqual(parts[1], str(h.rootfs / 'sdcard'))
                self.assertNotEqual(parts[1], str(h.rootfs / 'storage/emulated/0'))

            self.assertEqual(os.readlink(h.rootfs / 'mnt/sdcard'), '/mnt/手机存储')
            self.assertEqual(os.readlink(h.rootfs / 'root/内部存储'), '/sdcard/Download/DSHA')

    def test_base_requires_both_verified_paths_without_local_workspace(self):
        for mode in ('base_error', 'second_error', 'second_noop', 'wrong_inode'):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as td:
                h = StorageGuardHarness(Path(td))
                h.mode = mode
                st = h.run('init-base', check=False)
                self.assertNotEqual(st['_rc'], 0)
                self.assertEqual((st['STATE'], st['REASON'], st['BASE_READY']),
                                 ('ERROR', 'base_mount_failed', '0'))
                self.assertEqual(h.run('status')['STATE'], 'ERROR')
                self.assertFalse((h.rootfs / 'sdcard/Download/DSHA/工作区').exists())
                self.assertTrue((h.host_storage / 'Download/DSHA/工作区').is_dir())
                h.mode = ''
                recovered = h.run('init-base')
                self.assertEqual((recovered['STATE'], recovered['BASE_READY']), ('BASE', '1'))
                h.proc_mounts.write_text('')
                self.assertEqual(h.run('status')['STATE'], 'ERROR')

    def test_base_error_neither_escalates_nor_stops_pending_release(self):
        with tempfile.TemporaryDirectory() as td:
            h = StorageGuardHarness(Path(td))
            h.mode = 'base_error'
            temp = ('mount-temp', '--batch', 'a', '--root-session', 'rootA')
            for args in (temp, ('global-on',)):
                st = h.run(*args, check=False)
                self.assertNotEqual(st['_rc'], 0)
                self.assertEqual((st['STATE'], st['GLOBAL_ENABLED'], st['MOUNTED']), ('ERROR', '0', '0'))
            h.mode = ''
            h.run(*temp)
            h.proc_mounts.write_text(''.join(row for row in h.mounts_text().splitlines(True)
                                              if '/Download/DSHA' not in row))
            h.mode = 'base_error'
            self.assertNotEqual(h.run('init-base', check=False)['_rc'], 0)
            self.assertEqual(h.run('status')['BASE_READY'], '0')
            h.set_mono(1600)
            h.set_busy(True)
            self.assertEqual(h.run('tick', 'a')['TICK'], 'RETRY:30')
            h.set_busy(False)
            self.assertEqual(h.run('tick', 'a')['TICK'], 'RELEASED')
            self.assertEqual(h.run('status')['MOUNTED'], '0')

    def test_base_storage_failure_warns_without_blocking_start_or_terminal(self):
        for entry in ('start.sh', 'term.sh'):
            script = (ROOT / 'scripts' / entry).read_text()
            self.assertEqual(script, (ROOT / 'magisk-module/scripts' / entry).read_text())
            start = script.index('if [ ! -f "$STORAGE_GUARD" ]')
            end = script.index('# 恢复标准终端设置' if entry == 'term.sh' else '# 挂载宿主字体目录', start)
            block = script[start:end]
            self.assertIn('sh "$STORAGE_GUARD" init-base', block)
            self.assertNotIn('chroot', block)
            self.assertNotIn('mount ', block)
            with tempfile.TemporaryDirectory() as td:
                guard = Path(td) / 'guard'
                for code in (None, 1, 0):
                    with self.subTest(entry=entry, code=code):
                        if code is not None:
                            guard.write_text(f'exit {code}')
                        result = subprocess.run(['/bin/sh', '-ec', block + '\necho continued'],
                                                capture_output=True, text=True,
                                                env={'PATH': '/usr/bin:/bin', 'STORAGE_GUARD': str(guard)})
                        self.assertEqual(result.returncode, 0, result.stderr)
                        self.assertEqual(result.stdout.strip(), 'continued')
                        self.assertEqual('警告' in result.stderr, code != 0)
                        self.assertNotIn('STATUS:FAILED', result.stderr)

    def test_temp_mount_monotonic_ttl_and_same_batch_idempotency(self):
        with tempfile.TemporaryDirectory() as td:
            h = StorageGuardHarness(Path(td))
            h.run('init-base')
            st = h.run('mount-temp', '--batch', 'batch-001', '--ttl', '600', '--root-session', 'rootA')
            self.assertEqual(st['STATE'], 'TEMPORARY')
            self.assertEqual(st['MOUNTED'], '1')
            self.assertEqual(st['REMAINING_SEC'], '600')
            self.assertEqual(st['BATCH_ID'], 'batch-001')
            self.assertNotIn('dsha_storage_guard', h.mounts_text())

            # Advance 200 seconds: remaining drops to 400
            h.set_mono(1200)
            st2 = h.run('status')
            self.assertEqual(st2['REMAINING_SEC'], '400')

            # Same batch re-entry must NOT refresh expiry
            st3 = h.run('mount-temp', '--batch', 'batch-001', '--ttl', '600', '--root-session', 'rootA')
            self.assertEqual(st3['STATE'], 'TEMPORARY')
            self.assertEqual(st3['REMAINING_SEC'], '400')

            # term.sh init-base re-entry during active temporary mount must NOT tear down or refresh expiry
            st4 = h.run('init-base')
            self.assertEqual(st4['STATE'], 'TEMPORARY')
            self.assertEqual(st4['MOUNTED'], '1')
            self.assertEqual(st4['REMAINING_SEC'], '400')

            # A brand-new batch starts a fresh 10-minute window
            st5 = h.run('mount-temp', '--batch', 'batch-002', '--ttl', '600', '--root-session', 'rootA')
            self.assertEqual(st5['BATCH_ID'], 'batch-002')
            self.assertEqual(st5['REMAINING_SEC'], '600')
            self.assertEqual(h.run('tick', 'batch-001')['TICK'], 'STALE_BATCH')

    def test_expiry_normal_umount_and_busy_releasing_retry(self):
        with tempfile.TemporaryDirectory() as td:
            h = StorageGuardHarness(Path(td))
            h.run('init-base')
            h.run('mount-temp', '--batch', 'batch-exp', '--ttl', '600', '--root-session', 'rootA')

            h.set_mono(1599)
            self.assertEqual(h.run('tick', 'batch-exp')['TICK'], 'WAIT:1')

            # Expire while busy: must try normal umount only (no -l), enter RELEASING and retry every 30s
            h.set_busy(True)
            h.set_mono(1600)
            t1 = h.run('tick', 'batch-exp')
            self.assertEqual(t1['TICK'], 'RETRY:30')
            self.assertEqual(h.run('status')['STATE'], 'RELEASING')
            self.assertNotIn('LAZY ', h.umount_log_text())

            # Retry still busy
            h.set_mono(1630)
            self.assertEqual(h.run('tick', 'batch-exp')['TICK'], 'RETRY:30')
            self.assertEqual(h.run('status')['STATE'], 'RELEASING')
            self.assertNotIn('LAZY ', h.umount_log_text())

            # Free directory: next retry releases cleanly and restores ro tmpfs guard
            h.set_busy(False)
            h.set_mono(1660)
            self.assertEqual(h.run('tick', 'batch-exp')['TICK'], 'RELEASED')
            st = h.run('status')
            self.assertEqual(st['STATE'], 'BASE')
            self.assertEqual(st['MOUNTED'], '0')
            self.assertIn(f'dsha_storage_guard {h.rootfs}/mnt/手机存储 tmpfs', h.mounts_text())
            self.assertNotIn('LAZY ', h.umount_log_text())

    def test_freeze_prep_preserves_global_and_lazy_detaches_busy_temp_only(self):
        with tempfile.TemporaryDirectory() as td:
            h = StorageGuardHarness(Path(td))
            h.run('init-base')
            h.run('mount-temp', '--batch', 'batch-frz', '--ttl', '600', '--root-session', 'rootA')
            h.set_busy(True)

            frz = h.run('freeze-prep')
            self.assertEqual(frz['ACTION'], 'RELEASED_LAZY_DETACH')
            self.assertEqual(frz['STATE'], 'BASE')
            self.assertEqual(frz['MOUNTED'], '0')
            # Lazy detach was used strictly on /mnt/手机存储, while base DSHA stays mounted
            self.assertIn(f'LAZY {h.rootfs}/mnt/手机存储', h.umount_log_text())
            self.assertIn(str(h.rootfs / 'sdcard/Download/DSHA'), h.mounts_text())
            self.assertIn(f'dsha_storage_guard {h.rootfs}/mnt/手机存储 tmpfs', h.mounts_text())

            # Global mount must survive both release and freeze-prep
            h.set_busy(False)
            g = h.run('global-on')
            self.assertEqual(g['STATE'], 'GLOBAL')
            self.assertEqual(g['GLOBAL_ENABLED'], '1')
            self.assertEqual(g['MOUNTED'], '1')

            rel = h.run('release')
            self.assertEqual(rel['STATE'], 'GLOBAL')
            self.assertEqual(rel['MOUNTED'], '1')

            gfrz = h.run('freeze-prep')
            self.assertEqual(gfrz['ACTION'], 'PRESERVED_GLOBAL')
            self.assertEqual(gfrz['STATE'], 'GLOBAL')
            self.assertEqual(gfrz['MOUNTED'], '1')

    def test_expired_changed_owner_and_lost_mount_cannot_reenter(self):
        with tempfile.TemporaryDirectory() as td:
            h = StorageGuardHarness(Path(td))
            old = ('mount-temp', '--batch', 'old', '--root-session', 'A')
            h.run(*old)
            self.assertNotEqual(h.run('release', '--root-session', 'B', check=False)['_rc'], 0)
            h.set_mono(1100)
            self.assertNotEqual(h.run(*old[:-1], 'B', check=False)['_rc'], 0)
            self.assertEqual(h.run('status')['REMAINING_SEC'], '500')
            h.set_mono(1600)
            self.assertNotEqual(h.run(*old, check=False)['_rc'], 0)
            h.set_busy(True)
            self.assertEqual(h.run('tick', 'old')['TICK'], 'RETRY:30')
            self.assertNotEqual(h.run(*old, check=False)['_rc'], 0)
            self.assertEqual(h.run('status')['STATE'], 'RELEASING')
            h.set_busy(False)
            fresh = ('mount-temp', '--batch', 'fresh', '--root-session', 'B')
            self.assertEqual(h.run(*fresh)['REMAINING_SEC'], '600')
            self.assertEqual(h.run('tick', 'old')['TICK'], 'STALE_BATCH')
            h.proc_mounts.write_text('')
            self.assertNotEqual(h.run(*fresh, check=False)['_rc'], 0)
            self.assertEqual(h.run('status')['MOUNTED'], '0')

    def test_mount_failures_and_missing_global(self):
        for mode in ['bind_error', 'bind_noop']:
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as td:
                h = StorageGuardHarness(Path(td))
                h.mode = mode
                args = ('mount-temp', '--batch', 'b', '--root-session', 'A')
                st = h.run(*args, check=False)
                self.assertNotEqual(st['_rc'], 0)
                self.assertEqual((st['STATE'], st['MOUNTED']), ('ERROR', '0'))
                self.assertIn('dsha_storage_guard', h.mounts_text())
                h.mode = ''
                h.run('global-on')
                self.assertEqual(h.run(*args)['STATE'], 'GLOBAL')
                h.proc_mounts.write_text('')
                self.assertNotEqual(h.run(*args, check=False)['_rc'], 0)
                h.mode = mode
                self.assertNotEqual(h.run('init-base', check=False)['_rc'], 0)
                h.mode = ''
                self.assertEqual(h.run('init-base')['STATE'], 'GLOBAL')

    def test_failed_lazy_detach_keeps_release_pending(self):
        for cmd in [('freeze-prep',), ('release', '--force-lazy')]:
            with self.subTest(cmd=cmd), tempfile.TemporaryDirectory() as td:
                h = StorageGuardHarness(Path(td))
                h.run('mount-temp', '--batch', 'b', '--root-session', 'A')
                h.set_busy(True)
                h.mode = 'lazy_error'
                st = h.run(*cmd, check=False)
                self.assertNotEqual(st['_rc'], 0)
                self.assertEqual((st['STATE'], st['MOUNTED']), ('RELEASING', '1'))
                self.assertNotIn('RELEASED', st.get('ACTION', ''))
                self.assertEqual(h.run('tick', st['BATCH_ID'])['TICK'], 'RETRY:30')
                h.set_busy(False)
                self.assertEqual(h.run('tick', st['BATCH_ID'])['TICK'], 'RELEASED')

    def test_invalid_clock_or_custom_duration_cannot_extend_lease(self):
        with tempfile.TemporaryDirectory() as td:
            h = StorageGuardHarness(Path(td))
            args = ('mount-temp', '--batch', 'b', '--root-session', 'A')
            self.assertNotEqual(h.run(*args, '--ttl', '601', check=False)['_rc'], 0)
            h.mono_file.write_text('invalid')
            self.assertNotEqual(h.run(*args, check=False)['_rc'], 0)
            h.set_mono(1000)
            h.run(*args)
            h.set_mono(999)
            self.assertEqual(h.run('status')['REMAINING_SEC'], '0')
            self.assertEqual(h.run('tick', 'b')['TICK'], 'RELEASED')

    def test_global_off_and_concurrent_lock_safety(self):
        with tempfile.TemporaryDirectory() as td:
            h = StorageGuardHarness(Path(td))
            h.run('init-base')
            h.run('global-on')

            # Global off while busy -> enters RELEASING without lazy umount
            h.set_busy(True)
            off_busy = h.run('global-off')
            self.assertEqual(off_busy['GLOBAL_ENABLED'], '0')
            self.assertEqual(off_busy['STATE'], 'RELEASING')
            self.assertNotIn('LAZY ', h.umount_log_text())

            # Free and tick -> BASE
            h.set_busy(False)
            batch = off_busy['BATCH_ID']
            self.assertEqual(h.run('tick', batch)['TICK'], 'RELEASED')
            self.assertEqual(h.run('status')['STATE'], 'BASE')

            # Concurrent lock contention test
            errors = []
            def worker(idx: int):
                try:
                    if idx % 2 == 0:
                        h.run('mount-temp', '--batch', f'conc-{idx}', '--ttl', '600', '--root-session', 'rootA')
                    else:
                        h.run('release')
                except Exception as exc:
                    errors.append(exc)

            threads = [threading.Thread(target=worker, args=(i,)) for i in range(6)]
            for t in threads:
                t.start()
            for t in threads:
                t.join()

            self.assertEqual(errors, [])
            self.assertFalse((h.run_dir / 'storage-guard/lock').exists())
            final_state = h.run('status')['STATE']
            self.assertIn(final_state, ('BASE', 'TEMPORARY'))


if __name__ == '__main__':
    unittest.main()
