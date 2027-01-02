#!/usr/bin/env python3
"""冻结日志回归：使用临时文件及伪 /proc，所有信号/电源/通知操作均替换为桩。"""
from pathlib import Path
import shlex
import subprocess
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[1]
SCRIPT = REPO / 'scripts/idle-freezer.sh'
MIRROR = REPO / 'magisk-module/scripts/idle-freezer.sh'


class FreezerFixture(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix='dsha-freezer-test-')
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.proc = self.root / 'proc'
        self.proc.mkdir()
        self.guard = self.root / 'freezer-v1'
        self.guard.mkdir()
        self.log = self.root / 'test.log'
        self.events = self.root / 'effects'
        self.events.touch()
        self.epoch = 2_000_000_000
        self.pid = 55555
        self.snapshot()
        (self.root / 'enabled').touch()
        (self.root / 'dsh.pid').write_text(str(self.pid))
        random = self.proc / 'sys/kernel/random'
        random.mkdir(parents=True)
        (random / 'uuid').write_text('request-test-1\n')
        self.process(self.pid, 'node', 'S', '/usr/local/bin/node /usr/local/lib/node_modules/@deepseek-ai/dsh/lib/bin.js web')
        text = SCRIPT.read_text()
        # Include the production thresholds: the boundary tests must detect a changed shipped value.
        functions = text[text.index('IDLE_THRESHOLD_SCREEN_ON='):text.index('\ncase "$1" in')]
        # Redirect every sensitive path, even where a function is additionally stubbed below.
        for prefix in ('/proc/', '/dev/memcg/', '/sys/power/', '/data/adb/dsha/'):
            functions = functions.replace(prefix, str(self.root) + prefix)
        self.setup = f'''
RUN_DIR={shlex.quote(str(self.root))}
ROOTFS="$RUN_DIR/rootfs"
DSH_DIR="$RUN_DIR"
FREEZER_LOG="$RUN_DIR/test.log"
FREEZER_PID_FILE="$RUN_DIR/freezer.pid"
PID_FILE="$RUN_DIR/dsh.pid"
STATE_FILE="$RUN_DIR/freezer.state"
ENABLED_FILE="$RUN_DIR/enabled"
BLACKLIST_FILE="$RUN_DIR/idle-freeze-blacklist.conf"
CONTROL_LOCK="$RUN_DIR/control.lock"
GUARD="$RUN_DIR/freezer-v1"
CHILDREN="$GUARD/children"
ALARM="$RUN_DIR/freezer.alarm"
RESUMED="$RUN_DIR/freezer.resumed"
SCRIPT_PATH="$RUN_DIR/fake-script"
{functions}
''' + r'''
# Replace all real signals, timers, power operations, host mounts, broadcasts and daemon starts.
date() { if [ "$1" = +%s ]; then echo 2000000000; else echo '2033-05-18 00:00:00'; fi; }
record() { printf '%s\n' "$*" >> "$RUN_DIR/effects"; }
kill() {
    record "$@"
    case "$1" in
        -STOP)
            [ "${FAIL_STOP:-0}" != 1 ] || return 1
            [ "$PENDING_STOP" != "$2" ] || return 0
            [ "${NO_STOP:-0}" = 1 ] || sed -i 's/) S /) T /' "$RUN_DIR/proc/$2/stat"
            [ "${CHANGED_AFTER_STOP:-0}" != 1 ] || sed -i 's/ ok / agent /' "$GUARD/state"
            ;;
        -CONT)
            [ "${FAIL_CONT:-0}" != 1 ] || return 1
            [ "$FAIL_CHILD" != "$2" ] || return 1
            [ "$NO_CHILD" != "$2" ] || return 0
            sed -i 's/) T /) S /' "$RUN_DIR/proc/$2/stat" ;;
    esac
}
release_wakelock() { record release; }
acquire_wakelock() { record hold "$1"; [ "${FAIL_LOCK:-0}" != 1 ]; }
notify_core_state() { record notify "$@"; }
prepare_storage_for_freeze() { record storage; }
if [ "$CHECK_DAEMON_START" = 1 ]; then
    sh() { :; }  # Keep the real PID handshake, but never launch a daemon.
else
    start_daemon() { record start; [ "${FAIL_DAEMON:-0}" != 1 ]; }
    is_daemon_alive() { DAEMON_PID=88888; [ "${FAIL_DAEMON:-0}" != 1 ]; }
fi
is_screen_on() { [ "${SCREEN_OFF:-0}" != 1 ]; }
pgrep() {
    [ "$2" = 55555 ] || { [ -n "$NESTED" ] && { echo "$NESTED"; return 0; }; return 1; }
    [ -n "$WORKERS" ] || return 1
    printf '%s' "$WORKERS"
}
sleep() {
    [ -f "$GUARD/request" ] && [ ! -f "$GUARD/reply" ] || return 0
    read -r v pid ticks rev nonce < "$GUARD/request"
    case "$REPLY" in
        none) return 0 ;;
        wrong) nonce=wrong ;;
        changed) sed -i 's/ 42 / 43 /' "$GUARD/state" ;;
        work) sed -i 's/ ok / agent /' "$GUARD/state" ;;
        approval) printf '{"active":true}' > "$DSH_DIR/.approval_status.json" ;;
        screen) SCREEN_OFF=0 ;;
        child) WORKERS=72009 ;;
    esac
    sed -i "s/ ok - / ok $nonce /" "$GUARD/state"
    cp "$GUARD/state" "$GUARD/reply"
    [ "$REPLY" != mismatch ] || sed -i 's/ ok / agent /' "$GUARD/state"
}
wait_event() { record wait "$1"; [ "${WAITED:-0}" = 1 ] && EXITING=1; WAITED=1; }
'''

    def snapshot(self, *, pid=55555, ticks=991, rev=42, age=1900, stale=0, ready=1,
                 active=0, due=0, version=0, ack=0, reason='ok', ttys='-'):
        (self.guard / 'state').write_text(
            f'1 {pid} {ticks} {rev} {self.epoch-stale} {ready} {active} {self.epoch-age} '
            f'{due} {version} {ack} {reason} - {ttys}\n')

    def process(self, pid, comm, state, command):
        entry = self.proc / str(pid)
        entry.mkdir(exist_ok=True)
        (entry / 'stat').write_text(f'{pid} ({comm}) {state} 55555 {pid} {pid} 1 {pid} ' + '0 ' * 13 + '991\n')
        (entry / 'comm').write_text(comm + '\n')
        (entry / 'cmdline').write_bytes(command.encode().replace(b' ', b'\0') + b'\0')
        command_path = command.split()[0]
        if not command_path.startswith('/'):
            command_path = '/usr/bin/' + command_path
        binary = self.root / 'rootfs' / command_path.lstrip('/')
        binary.parent.mkdir(parents=True, exist_ok=True)
        binary.touch()
        (entry / 'exe').symlink_to(binary)

    def run_shell(self, suffix='do_daemon', shell=('sh',), **env):
        # Use only standard tools in the temporary tree; never inherit device wrappers,
        # approval hooks, user startup scripts or bridge environment variables.
        result = subprocess.run([*shell, '-c', self.setup + '\n' + suffix], cwd=self.root,
                                env=dict(PATH='/usr/bin:/bin', HOME=str(self.root), **env),
                                text=True, capture_output=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stderr, '')
        self.stdout = result.stdout
        return self.log.read_text() if self.log.exists() else result.stdout


class IdleFreezerTest(FreezerFixture):
    def test_mirror_and_syntax(self):
        self.assertEqual(SCRIPT.read_bytes(), MIRROR.read_bytes())
        self.assertIn('CHILDREN="$GUARD/children"', SCRIPT.read_text())
        subprocess.run(['sh', '-n', str(SCRIPT)], check=True)

    def test_full_and_lite_ship_same_host_freezer(self):
        build = (REPO / 'scripts/build-module.sh').read_text()
        lite = build.split('# 完整包编译流程', 1)[0]
        full = build.split('# 完整包编译流程', 1)[1]
        self.assertIn('cp -a "$MODULE_DIR/scripts" "$STAGE_LITE/"', lite)
        self.assertIn('uninstall.sh scripts rootfs.tar.gz', full)
        installer = (REPO / 'magisk-module/customize.lite.sh').read_text()
        self.assertIn('lan-proxy.sh idle-freezer.sh block-guard.sh', installer)
        self.assertIn('"$SCRIPTS_DIR/$base_script"', installer)
        workflow = (REPO / '.github/workflows/magisk-module-build.yml').read_text()
        self.assertIn('./scripts/build-module.sh --lite', workflow)
        self.assertIn('./scripts/build-module.sh full', workflow)

    def test_ten_minute_check_interval_for_both_screen_states(self):
        self.snapshot(active=1, reason='agent')
        for screen_off in ('0', '1'):
            with self.subTest(screen_off=screen_off):
                self.run_shell(SCREEN_OFF=screen_off)
                self.assertIn('wait 600', self.events.read_text())
                self.events.write_text('')

    def test_missing_activity_ignores_old_history(self):
        (self.guard / 'state').unlink()
        sessions = self.root / 'storages/session_projcache/sessions'
        sessions.mkdir(parents=True)
        (sessions / 'session-old.json').write_text('{"title":"Private"}')
        (self.root / 'agy').mkdir()
        (self.root / 'agy/agy-recent.json').write_text('{}')
        log = self.run_shell()
        self.assertIn('code=stale', log)
        self.assertNotIn('Private', log)
        self.assertNotIn('-STOP', self.events.read_text())

    def test_approval_and_no_command_leak(self):
        for value in ('{"active":true}', '{"active": true, "reason":"secret-command"}', '{broken'):
            (self.root / '.approval_status.json').write_text(value)
            self.log.write_text('')
            log = self.run_shell()
            self.assertIn('code=approval', log)
            self.assertNotIn('secret', log)
            self.assertNotIn('-STOP', self.events.read_text())

    def blacklist(self, text):
        (self.root / 'idle-freeze-blacklist.conf').write_text(text)

    def test_unlisted_workers_allow_freeze_and_legacy_whitelist_ignored(self):
        self.process(70001, 'MainThread', 'S', '/usr/local/bin/node /usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/dsh-ptc-runtime-node/lib/process.js 134217728')
        self.process(70002, 'codex', 'S', '/usr/local/bin/codex app-server')
        self.process(70003, 'python3', 'S', 'python3 worker.py')
        (self.root / 'idle-freeze-whitelist.conf').write_text('name:MainThread\nname:codex\nname:python3\n')
        log = self.run_shell(WORKERS='70001\n70002\n70003')
        self.assertIn('code=frozen', log)
        self.assertIn('-STOP 55555', self.events.read_text())
        self.assertNotIn('code=worker', log)

    def test_blacklisted_workers_include_waiting_exclude_zombie_and_control(self):
        self.process(70001, 'build (worker)', 'S', 'python3 secret-script --token secret-value')
        self.process(70002, 'zombie', 'Z', 'dead')
        self.process(70003, 'node', 'S', '/usr/local/bin/node /root/.dsh/dsha-lan-proxy.js')
        self.process(70004, 'paused', 'T', 'bash')
        (self.root / 'lan-proxy.pid').write_text('70003')
        self.blacklist('name:build (worker)\nname:zombie\nname:node\nname:paused\n')
        log = self.run_shell(WORKERS='70001\n70002\n70003\n70004\n')
        self.assertIn('数量: 2', log)
        self.assertIn('PID=70001 PPID=55555 状态=S 进程=build (worker)', log)
        self.assertIn('规则=name:build (worker)', log)
        self.assertIn('PID=70004 PPID=55555 状态=T', log)
        self.assertNotIn('70002', log)
        self.assertNotIn('70003', log)
        self.assertNotIn('secret', log)
        self.assertNotIn('-STOP', self.events.read_text())

    def test_worker_log_cap_with_blacklist(self):
        self.process(71000, 'node', 'S', '/usr/local/bin/node /root/.dsh/dsha-lan-proxy.js')
        for pid in range(71001, 71011):
            self.process(pid, 'worker', 'S', 'sh')
        (self.root / 'lan-proxy.pid').write_text('71000')
        self.blacklist('name:node\nname:worker\n')
        log = self.run_shell(WORKERS='\n'.join(map(str, range(71000, 71011))))
        self.assertIn('数量: 10', log)
        self.assertNotIn('PID=71000', log)
        self.assertIn('PID=71008', log)
        self.assertNotIn('PID=71009', log)

    def test_exact_name_blacklist(self):
        self.process(72001, 'build', 'S', 'node')
        self.process(72002, 'build-extra', 'S', 'node')
        self.blacklist('# only this name\n name:build \n')
        log = self.run_shell(WORKERS='72001\n72002')
        self.assertIn('数量: 1', log)
        self.assertIn('PID=72001 PPID=55555', log)
        self.assertIn('规则=name:build', log)
        self.assertNotIn('PID=72002', log)
        self.assertNotIn('-STOP', self.events.read_text())

    def test_script_argv_exact_with_spaces_and_metacharacters(self):
        self.process(72001, 'node', 'S', 'node')
        self.process(72002, 'node', 'S', 'node')
        script = '/work dir/job[1]$x.cjs'
        (self.proc / '72001/cmdline').write_bytes(b'node\0' + script.encode() + b'\0')
        (self.proc / '72002/cmdline').write_bytes(b'node\0' + (script + '.other').encode() + b'\0')
        self.blacklist('script:' + script)
        log = self.run_shell(WORKERS='72001\n72002')
        self.assertIn('数量: 1', log)
        self.assertIn('PID=72001 PPID=55555', log)
        self.assertIn('规则=script:' + script, log)
        self.assertNotIn('PID=72002', log)
        self.assertNotIn('-STOP', self.events.read_text())

    def test_busybox_awk_exact_argv_compatibility(self):
        import shutil
        if not shutil.which('busybox'):
            self.skipTest('busybox unavailable')
        self.process(72001, 'node', 'S', 'node /srv/long-job.cjs')
        self.blacklist('script:/srv/long-job.cjs\n')
        self.setup += '\nawk() { busybox awk "$@"; }\n'
        log = self.run_shell(WORKERS='72001')
        self.assertIn('规则=script:/srv/long-job.cjs', log)
        self.assertIn('code=worker', log)
        self.assertNotIn('-STOP', self.events.read_text())

    def test_invalid_rule_and_control_bytes_rejected(self):
        for text in ('name:', 'name:node/foo', 'script:relative', 'shell:node',
                     'name:no\tde', 'name:no\x00de', 'name:' + 'x' * 81):
            with self.subTest(rule=repr(text)):
                self.blacklist(text)
                result = self.run_shell('load_worker_blacklist; printf "%s|%s" "$BLACKLIST_ERROR" "$WORKER_BLACKLIST"')
                self.assertIn('格式无效', result)
                self.assertTrue(result.endswith('|'))

    def test_rules_never_execute_shell_text(self):
        self.process(72001, 'node', 'S', 'node')
        payload = '/srv/$(touch SHOULD_NOT_EXIST);`id`\\x.cjs'
        (self.proc / '72001/cmdline').write_bytes(b'node\0' + payload.encode() + b'\0')
        self.blacklist('script:' + payload)
        log = self.run_shell(WORKERS='72001')
        self.assertIn('规则=script:' + payload, log)
        self.assertFalse((self.root / 'SHOULD_NOT_EXIST').exists())

    def test_bad_file_fails_closed_and_blocks_freeze(self):
        self.process(72001, 'build', 'S', 'node')
        self.blacklist('name:build\nunknown:node\n')
        log = self.run_shell(WORKERS='72001')
        self.assertIn('格式无效', log)
        self.assertIn('code=bad_rules', log)
        self.assertIn('[BLACKLIST]', log)
        self.assertNotIn('-STOP', self.events.read_text())

    def test_symlink_blacklist_fails_closed(self):
        real = self.root / 'real.conf'
        real.write_text('name:build\n')
        (self.root / 'idle-freeze-blacklist.conf').symlink_to(real)
        log = self.run_shell()
        self.assertIn('code=bad_rules', log)
        self.assertNotIn('-STOP', self.events.read_text())

    def test_blacklist_size_and_rule_count_limits(self):
        for rules in ('#' + 'x' * 16384, 'name:build\n' * 129, 'script:/' + 'x' * 510):
            with self.subTest(size=len(rules)):
                self.blacklist(rules)
                output = self.run_shell('load_worker_blacklist; printf "%s|%s" "$BLACKLIST_ERROR" "$WORKER_BLACKLIST"')
                self.assertIn('黑名单', output)
                self.assertTrue(output.endswith('|'))

    def test_crlf_empty_and_comment_rules(self):
        self.process(72001, 'build', 'S', 'node')
        self.blacklist('  # comment\r\n\tname:build\t\r\n\r\n')
        log = self.run_shell(WORKERS='72001')
        self.assertIn('规则=name:build', log)
        self.assertIn('code=worker', log)
        self.assertNotIn('-STOP', self.events.read_text())

    def test_blacklist_is_reloaded_each_check(self):
        self.process(72001, 'build', 'S', 'node')
        self.blacklist('name:build')
        result = self.run_shell('''
WORKERS=72001
has_active_workers 55555
printf '%s\\n' "$ACTIVE_WORKER_COUNT"
printf '' > "$BLACKLIST_FILE"
has_active_workers 55555
printf '%s\\n' "$ACTIVE_WORKER_COUNT"
''')
        self.assertEqual(result, '1\n0\n')

    def test_idle_still_reaches_freeze_decision(self):
        self.assertIn('code=frozen', self.run_shell())
        self.assertIn('-STOP 55555', self.events.read_text())
        self.assertEqual((self.root / 'freezer.state').read_text().strip(), 'FROZEN')

    def test_host_log_unifies_into_container_with_trim_and_symlink_guard(self):
        rootfs = self.root / 'rootfs'
        dsh = rootfs / 'root/.dsh'
        run = self.root / 'run'
        dsh.mkdir(parents=True)
        run.mkdir()
        host_log = run / 'idle-freezer.log'
        container_log = dsh / 'idle-freezer.log'
        host_log.write_text('[HOST] old\n')
        container_log.write_text('[WAKE] prev\n')
        src = Path(__file__).resolve().parents[1] / 'scripts/idle-freezer.sh'
        funcs = src.read_text().split('freezer_log_target() {', 1)[1].split('notify_core_state() {', 1)[0]
        script = (
            f'ROOTFS="{rootfs}"\nRUN_DIR="{run}"\nDSH_DIR="{dsh}"\n'
            'FREEZER_LOG="$RUN_DIR/idle-freezer.log"\numask 077\n'
            + 'freezer_log_target() {' + funcs
            + '\nlog_msg CHECK "merged"\n'
        )
        res = subprocess.run(['bash', '-c', script], capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertTrue(host_log.is_symlink())
        self.assertEqual(host_log.resolve(), container_log.resolve())
        text = container_log.read_text()
        self.assertIn('[HOST] old', text)
        self.assertIn('[WAKE] prev', text)
        self.assertIn('merged', text)
        # 超过 512KB 时裁剪实体，保留软链不破裂
        container_log.write_bytes(b'A' * 520000 + b'\n')
        res = subprocess.run(['bash', '-c', script], capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertTrue(host_log.is_symlink())
        self.assertFalse(container_log.is_symlink())
        self.assertLessEqual(container_log.stat().st_size, 210000)
        self.assertIn('merged', container_log.read_text())
        # 实体被删除后（悬空软链），重新写入自动重建实体并保留软链
        container_log.unlink()
        res = subprocess.run(['bash', '-c', script], capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertTrue(host_log.is_symlink())
        self.assertTrue(container_log.is_file())
        # 容器内软链劫持必须被拒绝
        victim = self.root / 'victim'
        victim.write_text('untouched')
        container_log.unlink()
        container_log.symlink_to(victim)
        res = subprocess.run(['bash', '-c', script], capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertEqual(victim.read_text(), 'untouched')


if __name__ == '__main__':
    unittest.main(verbosity=2)
