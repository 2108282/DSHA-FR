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
        env = dict(os.environ)
        env.update({
            'DSHA_ROOTFS': str(self.rootfs),
            'DSHA_RUN_DIR': str(self.run_dir),
            'DSHA_HOST_STORAGE': str(self.host_storage),
            'DSHA_PROC_MOUNTS': str(self.proc_mounts),
            'DSHA_MONO_UPTIME_FILE': str(self.mono_file),
            'DSHA_MOUNT_BIN': str(self.mount_bin),
            'DSHA_UMOUNT_BIN': str(self.umount_bin),
            'DSHA_STAT_BIN': str(self.stat_bin),
            'DSHA_STORAGE_TTL_SEC': '600',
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
