#!/usr/bin/env python3
"""Host + Android contract regressions; no device calls, real signals, or real sleeps."""
from pathlib import Path
import runpy
import shlex
import shutil
import unittest

FreezerFixture = runpy.run_path(str(Path(__file__).with_name('test-idle-freezer.py')))['FreezerFixture']
SHELLS = [('sh',)]
if shutil.which('busybox'):
    SHELLS.append(('busybox', 'sh'))
if shutil.which('mksh'):
    SHELLS.append((shutil.which('mksh'),))


class FreezerProtocol(FreezerFixture):
    def reset(self, **fields):
        self.snapshot(**fields)
        self.events.write_text('')
        self.log.write_text('')
        for rel in ('freezer-v1/request', 'freezer-v1/reply', '.approval_status.json'):
            (self.root / rel).unlink(missing_ok=True)

    def assert_running(self):
        self.assertNotIn('-STOP', self.events.read_text())
        self.assertFalse((self.root / 'freezer.state').exists())

    def set_frozen(self):
        stat = self.proc / '55555/stat'
        stat.write_text(stat.read_text().replace(') S ', ') T '))
        (self.root / 'freezer.state').write_text('FROZEN\n')

    def test_timer_strict_boundaries(self):
        self.snapshot(age=1799)
        self.assertIn('code=recent', self.run_shell())
        self.assertIn('wait 1', self.events.read_text())
        self.assertNotIn('hold ', self.events.read_text())
        self.reset(age=1800)
        self.assertIn('code=frozen', self.run_shell())

    def test_screen_off_uses_remaining_idle_only(self):
        self.snapshot(age=240)
        self.run_shell(SCREEN_OFF='1')
        actions = self.events.read_text().splitlines()
        self.assertIn('hold 72', actions)  # 60 seconds left + bounded verification grace
        self.assertIn('wait 60', actions)
        self.assertNotIn('release', actions)
        self.assert_running()
        self.reset(age=360)
        self.assertIn('code=frozen', self.run_shell(SCREEN_OFF='1'))
        actions = self.events.read_text().splitlines()
        self.assertEqual(actions.count('release'), 1)
        self.assertLess(actions.index('-STOP 55555'), actions.index('storage'))
        self.assertLess(actions.index('storage'), actions.index('release'))
        self.assertEqual(actions[0], 'wait 600')
        self.assertEqual(actions.count('wait 600'), 1)

    def test_clock_rollback_rebases_idle_once(self):
        resumed = self.root / 'freezer.resumed'
        resumed.write_text(f'55555 991 {self.epoch + 3600}\n')
        self.run_shell(SCREEN_OFF='1')
        self.assertEqual(resumed.read_text(), f'55555 991 {self.epoch}\n')
        self.assertIn('wait 600', self.events.read_text())
        self.assert_running()
        self.setup = self.setup.replace('echo 2000000000;', 'echo 2000000001;')
        self.assertIn('code=frozen', self.run_shell(SCREEN_OFF='1'))

    def test_daemon_waits_ten_minutes_and_wake_has_no_grace(self):
        resumed = self.root / 'freezer.resumed'
        self.reset(age=4500)
        resumed.write_text(f'55555 991 {self.epoch - 1}\n')
        log = self.run_shell()
        actions = self.events.read_text().splitlines()
        self.assertEqual(actions[0], 'wait 600')
        self.assertIn('code=frozen', log)
        self.assertNotIn('wake_grace', log)
        self.assertNotIn('闲置 1 秒', log)

    def test_invalid_snapshot_and_busy_agents_deny_even_if_whitelisted(self):
        (self.root / 'idle-freeze-whitelist.conf').write_text('name:node\n')
        self.process(70001, 'node', 'S', 'node')
        for fields in (dict(pid=123), dict(ticks=990), dict(stale=361), dict(stale=-5),
                       dict(ready=0), dict(active=1), dict(age=-10), dict(rev='0'),
                       dict(age=0, active=2, reason='job'), dict(reason='agent'),
                       dict(reason='terminal'), dict(reason='interaction'),
                       dict(reason='maintenance'), dict(reason='clock'), dict(reason='disposed')):
            with self.subTest(fields=fields):
                self.reset(**fields)
                self.run_shell(WORKERS='70001', SCREEN_OFF='1')
                self.assert_running()
                self.assertNotIn('hold 312', self.events.read_text())
                self.assertIn('release', self.events.read_text())

    def test_unknown_format_does_not_evaluate_shell_input(self):
        state = self.guard / 'state'
        base = state.read_text()
        for malformed in (base + 'extra\n', base.replace('1 55555', '2 55555'),
                          base.replace(' 42 ', ' $(touch BAD) '), base.rstrip(),
                          base.replace(' ok ', ' ok  '), base.replace(' 42 ', ' 042 ')):
            state.write_text(malformed)
            self.run_shell()
            self.assert_running()
            self.assertFalse((self.root / 'BAD').exists())

    def test_final_handshake_rejects_races(self):
        self.process(72009, 'new-worker', 'S', 'python')
        for reply in ('none', 'wrong', 'changed', 'work', 'approval', 'screen', 'child', 'mismatch'):
            with self.subTest(reply=reply):
                self.reset(age=360)
                self.run_shell(REPLY=reply, SCREEN_OFF='1')
                self.assert_running()
                self.assertNotIn('storage', self.events.read_text())
                self.assertIn('release', self.events.read_text())
                self.assertEqual((self.guard / 'request').read_text(), '1 55555 991 42 request-test-1\n')

    def test_stop_failure_or_post_stop_race_rolls_back(self):
        for failure in ('FAIL_STOP', 'NO_STOP', 'CHANGED_AFTER_STOP'):
            with self.subTest(failure=failure):
                self.reset()
                log = self.run_shell(**{failure: '1'})
                self.assertIn('code=freeze_failed', log)
                self.assertFalse((self.root / 'freezer.state').exists())
                self.assertNotIn('notify 2', self.events.read_text())
                self.assertNotIn('storage', self.events.read_text())
                if failure != 'FAIL_STOP':
                    self.assertIn('-CONT 55555', self.events.read_text())

    def test_control_lock_excludes_competing_shell_and_recovers_on_exit(self):
        # Real advisory locks only on this test's temporary regular file. Never touch device locks.
        for shell in SHELLS:
            with self.subTest(shell=shell):
                self.run_shell('''
                    (
                        enter_control || exit 1
                        ( ! enter_control 9>>"$CONTROL_LOCK" ) || exit 1
                        # Keep the holder alive; a final nested command may be run in-place.
                        :
                    ) 9>>"$CONTROL_LOCK" || exit 1
                    enter_control 9>>"$CONTROL_LOCK" && enter_control 9>>"$CONTROL_LOCK"
                ''', shell=shell)
                self.assertTrue((self.root / 'control.lock').is_file())

    def test_manual_buttons_through_control_lock(self):
        # mksh closes descriptors opened by exec when it launches external flock.
        # Exercise the actual APK command path, not just do_freeze_now / do_wake.
        tools = ['']
        if shutil.which('toybox'):
            tools.append('flock() { ' + shlex.quote(shutil.which('toybox')) + ' flock "$@"; }')
        for shell in SHELLS:
            for tool in tools:
                with self.subTest(shell=shell, tool=tool):
                    self.events.write_text('')
                    self.run_shell(tool + '''
                        run_controlled freeze-now && run_controlled wake &&
                        run_controlled freeze-now && run_controlled wake
                    ''', shell=shell)
                    self.assertEqual(self.stdout, 'OK: Frozen PID 55555\nOK: wake\n' * 2)
                    actions = self.events.read_text().splitlines()
                    self.assertEqual(actions.count('-STOP 55555'), 2)
                    self.assertEqual(actions.count('-CONT 55555'), 2)
                    self.assertFalse((self.root / 'freezer.state').exists())

    def test_lock_fallback_uses_rootfs_tool_or_fails_closed(self):
        # No real chroot: verify the selected executable and its inherited descriptor only.
        utility = self.root / 'rootfs/usr/bin/flock'
        utility.parent.mkdir(exist_ok=True, parents=True)
        utility.touch(mode=0o700)
        self.run_shell('''
            chroot() {
                [ "$1:$2:$3:$4" = "$ROOTFS:/usr/bin/flock:-n:9" ] || return 1
                /usr/bin/flock "$3" "$4"
            }
            PATH="$RUN_DIR/no-path-tools"
            enter_control 9>>"$CONTROL_LOCK"
        ''')
        utility.unlink()
        self.run_shell('''
            log_msg() { record "$@"; }
            PATH="$RUN_DIR/no-path-tools"
            ! enter_control 9>>"$CONTROL_LOCK"
        ''')
        self.assertIn('code=control_unavailable', self.events.read_text())

    def test_rollback_cancels_pending_stop_on_blocked_child(self):
        self.process(74001, 'agy', 'D', '/root/.local/bin/agy acp')
        self.run_shell(WORKERS='74001', PENDING_STOP='74001')
        self.assertIn('-CONT 74001', self.events.read_text())
        self.assertIn('-CONT 55555', self.events.read_text())
        self.assertNotIn('storage', self.events.read_text())
        self.assertFalse((self.guard / 'children').exists())

    def test_explicit_wake_interrupts_pending_freeze_before_storage(self):
        self.run_shell('''
            request_permit() {
                ( ! enter_control wake 9>>"$CONTROL_LOCK" ) || exit 1
                check_policy "$THRESHOLD"
            }
            do_daemon
        ''')
        self.assertEqual((self.root / 'freezer.resumed').read_text(), f'55555 991 {self.epoch}\n')
        self.assertIn('-USR1 88888', self.events.read_text())
        self.assertNotIn('storage', self.events.read_text())
        self.assert_running()

    def test_explicit_wake_during_storage_even_on_caller_timeout(self):
        self.run_shell('''
            prepare_storage_for_freeze() {
                record storage
                ( ! enter_control wake 9>>"$CONTROL_LOCK" ) || exit 1
            }
            do_daemon
        ''')
        actions = self.events.read_text().splitlines()
        self.assertLess(actions.index('-STOP 55555'), actions.index('storage'))
        self.assertLess(actions.index('storage'), actions.index('-CONT 55555'))
        self.assertNotIn('notify 2', self.events.read_text())
        self.assertFalse((self.root / 'freezer.state').exists())

    def test_screen_on_during_storage_does_not_thaw(self):
        self.run_shell('prepare_storage_for_freeze() { interrupt_wait; }; do_daemon')
        self.assertNotIn('-CONT', self.events.read_text())
        self.assertTrue((self.root / 'freezer.state').exists())

    def test_storage_failure_is_not_reported_as_success(self):
        self.run_shell('prepare_storage_for_freeze() { return 1; }; do_daemon')
        self.assertIn('-CONT 55555', self.events.read_text())
        self.assertNotIn('notify 2', self.events.read_text())
        self.assertFalse((self.root / 'freezer.state').exists())
        self.assertIn('code=freeze_failed', self.log.read_text())

    def test_fifteen_minute_rule_version_and_no_schedule(self):
        for seconds, ack in ((-60, 45), (0, 45), (300, 45), (900, 45), (901, 44), (3600, 0)):
            with self.subTest(seconds=seconds, ack=ack):
                self.reset(due=self.epoch + seconds, version=45, ack=ack)
                self.run_shell()
                self.assert_running()
        self.reset(due=self.epoch + 901, version=45, ack=45)
        self.assertIn('code=frozen', self.run_shell())

    def test_approved_service_must_have_exact_argv_and_binary(self):
        for pid, cmd in enumerate(('agy acp', '/root/.local/bin/agy ask acp',
                                   '/root/.local/bin/agy acp-extra', 'node /other/relay.cjs',
                                   '/usr/local/bin/node /opt/dsh-app/phone/relay.cjs.other',
                                   '/usr/local/bin/node /root/app/server.js',
                                   '/usr/bin/python3 /opt/dsh-app/phone/relay.cjs',
                                   '/usr/bin/python3 acp'), 71000):
            comm = 'MainThread' if pid >= 71005 else Path(cmd.split()[0]).name
            self.process(pid, comm, 'S', cmd)
            with self.subTest(cmd=cmd, comm=comm):
                self.assertIn('code=worker', self.run_shell(WORKERS=str(pid)))
                self.assert_running()
        self.process(73000, 'agy', 'S', '/root/.local/bin/agy acp --disable-telemetry')
        self.assertIn('code=worker', self.run_shell(WORKERS='73000', NESTED='73001'))
        self.assert_running()
        self.assertIn('code=frozen', self.run_shell(WORKERS='73000'))
        self.assertIn('-STOP 73000', self.events.read_text())

    def test_node24_mainthread_relay_exempted_only_with_exact_binary_and_no_children(self):
        # Node 24 将主线程 /proc/PID/comm 设为 MainThread，仍需按真实二进制与精确 argv[1] 识别常驻中继
        self.process(73002, 'MainThread', 'S', '/usr/local/bin/node /opt/dsh-app/phone/relay.cjs /var/lib/dsh-app/phone/bridge.json')
        self.assertIn('code=worker', self.run_shell(WORKERS='73002', NESTED='73003'))
        self.assert_running()
        self.assertIn('code=frozen', self.run_shell(WORKERS='73002'))
        self.assertIn('-STOP 73002', self.events.read_text())

    def test_terminal_requires_valid_idle_pid_foreground_and_no_children(self):
        self.process(73000, 'bash', 'S', 'bash')
        self.run_shell(WORKERS='73000')
        self.assert_running()
        self.reset(ttys='73000')
        self.run_shell(WORKERS='73000', NESTED='73001')
        self.assert_running()
        stat = self.proc / '73000/stat'
        base = stat.read_text()
        stat.write_text(base.replace(' 1 73000 ', ' 1 75123 '))
        self.run_shell(WORKERS='73000')
        self.assert_running()
        stat.write_text(base)
        self.assertIn('code=frozen', self.run_shell(WORKERS='73000'))

    def test_manual_test_and_already_paused_children(self):
        self.process(74000, 'bash', 'T', 'bash')
        (self.guard / 'state').unlink()
        self.guard.rmdir()
        self.run_shell('do_freeze_now; do_wake wake', WORKERS='74000')
        self.assertIn('OK: Frozen PID 55555\nOK: wake\n', self.stdout)
        self.assertTrue(self.guard.is_dir())
        self.assertIn('storage', self.events.read_text())
        self.assertNotIn('74000', self.events.read_text())

    def test_partial_child_resume_retries_with_running_main(self):
        self.process(74001, 'bash', 'S', 'bash')
        self.process(74002, 'bash', 'S', 'bash')
        self.run_shell('do_freeze_now', WORKERS='74001 74002')
        manifest = self.guard / 'children'
        self.assertEqual(manifest.read_text(), '74001 991\n74002 991\n')
        self.run_shell('! do_wake wake', FAIL_CHILD='74001')
        self.assertNotIn('OK:', self.stdout)
        self.assertIn(') S ', (self.proc / '55555/stat').read_text())
        self.assertIn(') T ', (self.proc / '74001/stat').read_text())
        self.assertTrue(manifest.exists())
        self.run_shell('! do_wake wake', NO_CHILD='74001')  # CONT returned zero without resuming.
        self.assertTrue(manifest.exists())
        self.assertNotIn('OK:', self.stdout)
        self.run_shell('do_wake wake')
        self.assertEqual(self.stdout, 'OK: wake\n')
        self.assertIn(') S ', (self.proc / '74001/stat').read_text())
        self.assertFalse(manifest.exists())
        events = self.events.read_text().splitlines()
        self.assertEqual(events.count('-CONT 74001'), 3)
        self.assertEqual(events.count('-CONT 74002'), 1)
        self.assertEqual(events.count('-CONT 55555'), 1)

    def test_recovery_does_not_signal_reused_pid_or_need_frozen_marker(self):
        self.process(74001, 'bash', 'T', 'bash')
        self.process(74002, 'bash', 'T', 'bash')
        (self.guard / 'children').write_text('74001 990\n74002 991\n')
        self.run_shell('do_wake wake')
        self.assertNotIn('-CONT 74001', self.events.read_text())
        self.assertIn('-CONT 74002', self.events.read_text())
        self.assertNotIn('-CONT 55555', self.events.read_text())

    def test_running_wake_does_not_touch_other_locks(self):
        self.run_shell('do_wake wake; do_wake wake')
        self.assertEqual(self.stdout, 'OK: wake\nOK: wake\n')
        self.assertEqual(self.events.read_text(), '')

    def test_manual_wake_waits_for_its_own_delayed_daemon(self):
        self.run_shell('do_freeze_now')
        self.process(88888, 'sh', 'S', f'sh {self.root}/fake-script daemon')
        self.run_shell('''
            polls=0
            sleep() {
                [ "$1" = 0.05 ] || exit 1
                polls=$((polls + 1))
                case "$polls" in
                    1) echo 88888 > "$FREEZER_PID_FILE" ;;  # A stale daemon is not our child.
                    24) ln -s 88888 "$RUN_DIR/proc/$!" && echo "$!" > "$FREEZER_PID_FILE" ;;
                esac
            }
            do_wake wake && [ "$polls" = 24 ]
        ''', CHECK_DAEMON_START='1')
        self.assertEqual(self.stdout, 'OK: wake\n')
        pid = (self.root / 'freezer.pid').read_text().strip()
        self.assertIn(f'-0 {pid}', self.events.read_text().splitlines())
        self.assertNotIn(f'-USR1 {pid}', self.events.read_text().splitlines())
        self.assertFalse((self.root / 'freezer.state').exists())
        self.assertFalse((self.guard / 'children').exists())

    def test_daemon_timeout_keeps_wake_retryable_after_thaw(self):
        self.process(74001, 'bash', 'S', 'bash')
        self.run_shell('do_freeze_now', WORKERS='74001')
        self.run_shell('''
            polls=0
            sleep() { polls=$((polls + 1)); [ "$polls" -le 40 ] || exit 1; }
            ! do_wake wake && [ "$polls" = 40 ]
        ''', CHECK_DAEMON_START='1')
        self.assertEqual(self.stdout, '')
        self.assertIn('code=daemon_timeout', self.log.read_text())
        self.assertIn(') S ', (self.proc / '55555/stat').read_text())
        self.assertTrue((self.root / 'freezer.state').exists())
        self.assertEqual((self.guard / 'children').read_text(), '')
        self.assertNotIn('notify 1', self.events.read_text())
        # A user pause after the original thaw must survive the retry.
        child = self.proc / '74001/stat'
        child.write_text(child.read_text().replace(') S ', ') T '))
        # The daemon appeared late: retry must finish the handoff, not take the fast path.
        self.run_shell('do_wake wake')
        self.assertEqual(self.stdout, 'OK: wake\n')
        self.assertIn(') T ', child.read_text())
        actions = self.events.read_text().splitlines()
        self.assertEqual(actions.count('-CONT 55555'), 1)
        self.assertEqual(actions.count('-CONT 74001'), 1)
        self.assertEqual(actions.count('-0 88888'), 1)
        self.assertEqual(actions.count('-USR1 88888'), 0)
        self.assertEqual(actions.count('notify 1 解冻恢复'), 1)
        self.assertFalse((self.root / 'freezer.state').exists())
        self.assertFalse((self.guard / 'children').exists())

    def test_wake_does_not_commit_before_signal_and_main_recheck(self):
        self.run_shell('do_freeze_now')
        # Simulate a daemon exiting before USR1, then a changed main instance on retry.
        self.run_shell('start_daemon() { kill() { return 1; }; }; ! do_wake wake')
        self.assertEqual(self.stdout, '')
        self.assertTrue((self.root / 'freezer.state').exists())
        self.run_shell('start_daemon() { echo 55556 > "$PID_FILE"; }; ! do_wake wake')
        self.assertEqual(self.stdout, '')
        self.assertTrue((self.root / 'freezer.state').exists())
        self.assertTrue((self.guard / 'children').exists())
        self.assertNotIn('notify 1', self.events.read_text())

    def test_legacy_wake_retries_without_rescanning_paused_jobs(self):
        self.set_frozen()
        (self.guard / 'state').unlink()
        self.guard.rmdir()  # Pre-v1 freeze: only freezer.state is present.
        self.process(74001, 'bash', 'T', 'bash')
        self.run_shell('! do_wake wake', WORKERS='74001', FAIL_DAEMON='1')
        self.assertEqual(self.stdout, '')
        self.assertIn(') S ', (self.proc / '74001/stat').read_text())
        self.process(74002, 'bash', 'T', 'bash')  # Paused by the user after thaw.
        self.run_shell('do_wake wake', WORKERS='74001 74002')
        self.assertEqual(self.stdout, 'OK: wake\n')
        self.assertIn(') T ', (self.proc / '74002/stat').read_text())
        self.assertNotIn('-CONT 74002', self.events.read_text())
        self.assertFalse((self.root / 'freezer.state').exists())
        self.assertFalse((self.guard / 'children').exists())

    def test_real_stopped_and_failed_resume_are_not_success(self):
        self.set_frozen()
        self.run_shell('! do_wake wake', FAIL_CONT='1')
        self.assertNotIn('OK:', self.stdout)
        self.assertTrue((self.root / 'freezer.state').exists())
        self.run_shell('! do_wake wake', FAIL_DAEMON='1')
        self.assertNotIn('OK:', self.stdout)
        (self.root / 'dsh.pid').unlink()
        self.run_shell('! do_wake wake')
        self.assertEqual(self.stdout, 'ERR: stopped\n')

    def test_scheduled_revalidates_old_snapshot_instance_and_due(self):
        self.set_frozen()
        due = self.epoch + 300
        self.snapshot(due=due, version=77, ack=77, stale=4000)
        self.run_shell(f'! do_wake scheduled 76 {due} && ! do_wake scheduled 77 {due-1}')
        self.assertEqual(self.events.read_text(), '')
        self.run_shell(f'do_wake scheduled 77 {due}; do_wake scheduled 77 {due}')
        self.assertEqual(self.stdout, 'OK: scheduled\nOK: scheduled\n')
        self.assertEqual((self.guard / 'resume').read_text(), '1 55555 991\n')
        actions = self.events.read_text().splitlines()
        self.assertEqual(actions.count('hold 390'), 1)
        self.assertEqual(actions.count('-CONT 55555'), 1)
        self.assertNotIn('release', actions)
        self.assertFalse((self.root / 'freezer.state').exists())

    def test_pending_schedule_needs_working_lock_even_with_screen_on(self):
        self.snapshot(due=self.epoch + 901, version=77, ack=77)
        for screen in ('0', '1'):
            with self.subTest(screen=screen):
                self.assertIn('code=lock_failed', self.run_shell(FAIL_LOCK='1', SCREEN_OFF=screen))
                self.assert_running()
        self.snapshot()
        self.assertIn('code=frozen', self.run_shell(FAIL_LOCK='1'))

    def test_valid_alarm_with_lock_failure_still_thaws_without_success_receipt(self):
        self.set_frozen()
        self.snapshot(due=self.epoch + 300, version=77, ack=77)
        self.run_shell(f'! do_wake scheduled 77 {self.epoch + 300}', FAIL_LOCK='1')
        self.assertNotIn('OK:', self.stdout)
        self.assertIn('-CONT 55555', self.events.read_text())
        self.assertEqual((self.guard / 'resume').read_text(), '1 55555 991\n')
        self.assertFalse((self.root / 'freezer.state').exists())
        self.assertFalse((self.root / 'freezer.alarm').exists())

    def test_scheduled_running_still_calibrates_and_rejects_lock_failure(self):
        self.snapshot(due=self.epoch - 100, version=77, ack=0)
        self.run_shell(f'! do_wake scheduled 77 {self.epoch - 100}', FAIL_LOCK='1')
        self.assertNotIn('OK:', self.stdout)
        self.assertTrue((self.guard / 'resume').exists())
        self.run_shell(f'do_wake scheduled 77 {self.epoch - 100}; do_daemon')
        self.assertIn('OK: scheduled', self.stdout)
        self.assertIn('hold 60', self.events.read_text())
        self.assertNotIn('release', self.events.read_text())
        self.assertNotIn('-CONT', self.events.read_text())
        self.assertTrue((self.guard / 'resume').exists())

    def test_screen_operations_never_thaw_or_start_disabled_service(self):
        self.set_frozen()
        self.run_shell('do_command screen-on; do_command screen-off')
        self.assertEqual(self.events.read_text(), '')
        self.snapshot(due=self.epoch + 299, version=77)
        (self.root / 'enabled').unlink()
        self.run_shell('do_command screen-off; ! do_command scheduled 77 2000000299')
        self.assertEqual(self.events.read_text(), '')

    def test_screen_off_takes_a_bounded_lock_before_daemon_signal(self):
        self.run_shell('do_command screen-off')
        self.assertEqual(self.events.read_text().splitlines(), ['hold 12', '-USR1 88888'])
        self.events.write_text('')
        self.run_shell('do_command screen-on')
        self.assertEqual(self.events.read_text().splitlines(), ['-USR1 88888'])

    def test_sleep_interrupt_only_targets_daemons_own_child(self):
        self.process(71000, 'sleep', 'S', 'sleep')
        self.run_shell('WAITER=71000; interrupt_wait; [ "$PENDING" = 1 ]')
        self.assertEqual(self.events.read_text(), '')
        self.run_shell('sed -i "s/) S 55555 /) S $$ /" "$RUN_DIR/proc/71000/stat"; '
                       'WAITER=71000; interrupt_wait; [ "$PENDING" = 1 ]')
        self.assertEqual(self.events.read_text(), '-TERM 71000\n')

    def test_missing_screen_information_denies_freeze(self):
        self.run_shell('is_screen_on() { return 2; }; do_daemon')
        self.assert_running()
        self.assertIn('code=screen_unknown', self.log.read_text())

    def test_stale_lan_pid_does_not_exempt_worker(self):
        self.process(71000, 'node', 'S', '/usr/local/bin/node /work/my-script.js')
        (self.root / 'lan-proxy.pid').write_text('71000')
        self.run_shell(WORKERS='71000')
        self.assert_running()

    def test_signal_sets_pending_and_suppresses_wait(self):
        self.setup = self.setup.replace('wait_event() { record wait "$1"; [ "${WAITED:-0}" = 1 ] && EXITING=1; WAITED=1; }', '')
        self.run_shell('PENDING=0; interrupt_wait; wait_event 600; [ "$PENDING" = 1 ]')
        self.assertEqual(self.events.read_text(), '')

    @unittest.skipUnless(shutil.which('busybox'), 'busybox unavailable')
    def test_busybox_full_cycle_with_fake_proc(self):
        self.run_shell('do_daemon; do_wake wake', shell=('busybox', 'sh'))
        self.assertEqual(self.stdout, 'OK: wake\n')
        self.assertIn('-STOP 55555', self.events.read_text())
        self.assertIn('-CONT 55555', self.events.read_text())


if __name__ == '__main__':
    unittest.main(verbosity=2)
