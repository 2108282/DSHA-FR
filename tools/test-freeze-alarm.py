#!/usr/bin/env python3
"""Run the production alarm policy with a fake clock and device. No APK, su, sockets or broadcasts."""
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

MAIN = Path(__file__).resolve().parents[1] / 'app/src/main'
JAVA = MAIN / 'java/com/deepseekharness/app'
ANDROID = '{http://schemas.android.com/apk/res/android}'

PROBE = r'''package com.deepseekharness.app;
import java.io.IOException;
import java.util.UUID;
import static com.deepseekharness.app.FreezeAlarmPlan.*;

final class AlarmProbe implements Device {
    long now = 1_900_000_000_000L;
    boolean enabled = true, exact = true, deny = false, diskError = false, transientError = false;
    String file;
    int count;
    Entry alarm;
    public long now() { return now; }
    public boolean enabled() { return enabled; }
    public boolean exact() { return exact; }
    public boolean registered() { return alarm != null; }
    public void cancel() { alarm = null; }
    public void arm(Entry entry) {
        assert alarm == null : "two alarms";
        if (deny) throw new SecurityException();
        if (transientError) throw new IllegalStateException();
        count++;
        alarm = entry;
    }
    public void save(String snapshot) throws IOException {
        if (diskError && snapshot.contains(" armed ")) throw new IOException();
        file = snapshot;
    }
    FreezeAlarmPlan load() { return new FreezeAlarmPlan(this, file); }
    static String id() { return UUID.randomUUID().toString(); }
    static String plan(String id, long version, long due) {
        return "/app/freeze/plan?v=1&request_id=" + id + "&version=" + version + "&due_ms=" + due;
    }
    static String query(String id) { return "/app/freeze/status?v=1&request_id=" + id; }
    void expect(String path, String state, long highest) {
        String result = load().request(path);
        assert result.contains("\"status\":\"" + state + "\"") : result;
        assert result.endsWith("\"current_version\":" + highest + "}") : result;
    }
    Entry begin(Entry e) throws Exception { return load().begin(e.id, e.version, e.due, e.trigger, e.attempt); }
    Entry deliver() throws Exception {
        Entry e = alarm;
        alarm = null; // consume the one-shot token before BroadcastReceiver runs
        return begin(e);
    }
    void run() throws Exception {
        String first = id(), second = id(), third = id();
        long due = now + 3_600_000L;
        expect(query(first), "unknown", 0);
        expect(plan(first, 1, due), "armed", 1);
        Entry old = alarm;
        assert old.trigger == due - 300_000L;
        expect(plan(first, 1, due), "armed", 1);
        String ack = load().request(query(first));
        assert ack.equals("{\"v\":1,\"request_id\":\"" + first + "\",\"version\":1,\"due_ms\":"
                + due + ",\"status\":\"armed\",\"current_version\":1}") : ack;
        assert count == 1 : "lost ACK must not arm twice";
        expect(plan(second, 1, due), "stale", 1);
        expect(plan(first, 2, due), "stale", 1);
        expect(plan(first, 1, due + 1), "stale", 1);
        expect(plan(second, 2, due + 60_000L), "armed", 2);
        expect(query(first), "stale", 2);
        expect(plan(first, 3, due), "stale", 2);
        assert begin(old) == null;
        expect(plan(third, 3, 0), "cancelled", 3);
        expect(plan(third, 3, 0), "cancelled", 3);
        assert alarm == null;
        load().restore(false);
        assert alarm == null;
        expect(plan(id(), 2, due), "stale", 3);
        expect(plan(id(), 4, due) + "&due_ms=1", "failed", 3);
        expect(plan(id(), 4, due).replace("v=1", "v=2"), "failed", 3);
        expect(plan("abc", 4, due), "failed", 3);
        expect(plan(id(), 4, -1), "failed", 3);
        expect(plan(id(), Long.MAX_VALUE, due), "failed", 3);
        expect(plan(id(), 4, now), "failed", 4);
        assert alarm == null;
        String a = id();
        exact = false;
        expect(plan(a, 5, due), "permission", 5);
        exact = true;
        load().restore(true);
        expect(query(a), "armed", 5);
        exact = false;
        expect(query(a), "permission", 5);
        exact = true;
        alarm = null;
        expect(query(a), "failed", 5);
        load().restore(true); // boot or package update
        assert alarm.trigger == due - LEAD_MS;
        now -= 10_000L;
        assert deliver() == null; // clock rollback: rearm, do not wake early
        assert alarm.trigger == due - LEAD_MS;
        now = alarm.trigger;
        Entry active = deliver();
        assert active != null && begin(active) == null;
        load().finish(active, false);
        assert alarm.attempt == 1 && alarm.trigger == now + 30_000L;
        assert begin(active) == null;
        now = alarm.trigger;
        active = deliver();
        load().finish(active, false);
        assert alarm.attempt == 2 && alarm.trigger == now + 120_000L;
        now = alarm.trigger;
        active = deliver();
        load().finish(active, false);
        expect(query(a), "failed", 5);
        assert alarm == null;
        String b = id();
        expect(plan(b, 6, due), "armed", 6);
        assert alarm.trigger == now + 1000L;
        now = due - 3_600_000L; // time rolled back from the near window
        expect(query(b), "failed", 6);
        load().restore(false);
        assert alarm.trigger == due - LEAD_MS;
        expect(query(b), "armed", 6);
        now = due + 5000L; // late Doze broadcast is still the same valid plan
        assert load().restore(false) == null;
        active = deliver();
        assert active != null;
        load().finish(active, true);
        expect(query(b), "fired", 6);
        assert begin(active) == null;
        load().restore(false);
        assert alarm == null;
        due = now + 2_000_000L;
        deny = true;
        expect(plan(id(), 7, due), "permission", 7);
        deny = false;
        diskError = true;
        String c = id();
        expect(plan(c, 8, due), "failed", 8);
        expect(query(c), "failed", 8);
        assert alarm == null : "orphaned registration";
        diskError = false;
        expect(plan(id(), 9, due), "armed", 9);
        old = alarm;
        load().setStopped(true);
        assert alarm == null && begin(old) == null;
        expect(plan(id(), 10, due), "failed", 10);
        expect(plan(id(), 11, 0), "cancelled", 11);
        load().setStopped(false);
        enabled = false;
        expect(plan(id(), 12, due), "failed", 12);
        enabled = true;
        expect(plan(id(), 13, due), "armed", 13);
        now = alarm.trigger;
        active = deliver();
        String d = id();
        expect(plan(d, 14, due + LEAD_MS), "armed", 14);
        load().finish(active, false); // old asynchronous completion cannot clobber new plan
        expect(query(d), "armed", 14);
        now = alarm.trigger;
        assert deliver() != null;
        assert load().recover(false) == null; // app process killed between invocation and confirmation
        assert alarm.attempt == 1 && alarm.trigger == now + 30_000L;
        assert load().recover(false) == null;
        assert alarm.attempt == 1;
        now = alarm.trigger;
        active = deliver();
        assert alarm.attempt == 2 && alarm.trigger == now + 120_000L;
        now = alarm.trigger;
        Entry backup = deliver(); // no finish() for prior attempt: watchdog takes over
        load().finish(active, false);
        load().finish(backup, true);
        assert alarm == null;
        expect(query(d), "fired", 14);
        String last = id();
        expect(plan(last, 15, now + 3_600_000L), "armed", 15);
        now = alarm.trigger;
        active = deliver();
        old = alarm;
        load().finish(active, true);
        assert alarm == null && begin(old) == null;
        expect(query(last), "fired", 15);
        recoveries();
        for (String corrupt : new String[]{"corrupt", "1 0 " + id() + " 22 0 permission 1000 0",
                "1 0 " + id() + " 22 1000 dispatching 999 2"}) {
            try { new FreezeAlarmPlan(this, corrupt); throw new AssertionError(); }
            catch (IllegalArgumentException expected) {}
        }
        System.out.println("OK: alarm ACK / replay / recovery / permission / stop / retries / storage");
    }
    void recoveries() throws Exception {
        String a = id();
        long due = now + 3_600_000L;
        expect(plan(a, 16, due), "armed", 16);
        Entry original = alarm;
        int before = count;
        // A time-zone change does not invalidate a working alarm or require a disk write.
        transientError = diskError = true;
        assert load().restore(false) == null && alarm == original && count == before;
        assert load().recover(false) == null && alarm == original && count == before;
        transientError = diskError = false;
        expect(query(a), "armed", 16);

        // Rebuilding a lost earlier registration can fail transiently. It must not publish
        // a false success or become a permanent failure that can strand a frozen Host.
        alarm = null;
        transientError = true;
        assert load().restore(false) == null && alarm == null;
        expect(query(a), "failed", 16);
        transientError = false;
        diskError = true;
        assert load().recover(false) == null && alarm == null;
        expect(query(a), "failed", 16);
        diskError = false;
        assert load().recover(false) == null && alarm.trigger == original.trigger;
        expect(query(a), "armed", 16);

        // The one-shot has been consumed, but the process died before begin(). Cold
        // bridge recovery and the pending broadcast compete for the very same identity.
        now = original.trigger + 5000L;
        alarm = null;
        before = count;
        Entry missed = load().recover(false);
        assert missed != null && count == before && alarm == null;
        Entry active = begin(missed);
        assert active != null && begin(original) == null && alarm.attempt == 1;
        load().finish(active, false); // e.g. cache/ProcessBuilder failed after begin()
        assert alarm.attempt == 1 && alarm.trigger == now + 30_000L;

        // On cold start a consumed backup must run now, not be rejected in favor of
        // another registration. Exercise both orderings of bridge startup vs receiver.
        String b = id();
        expect(plan(b, 17, due + LEAD_MS), "armed", 17);
        now = alarm.trigger;
        Entry abandoned = deliver();
        Entry backup = alarm;
        now = backup.trigger + 5000L;
        alarm = null;
        before = count;
        missed = load().recover(false);
        assert missed != null && missed.trigger == backup.trigger && count == before;
        active = begin(backup);
        assert active != null && begin(missed) == null && alarm.attempt == 2;
        load().finish(abandoned, true);
        assert alarm.attempt == 2; // previous completion cannot consume current backup
        now = alarm.trigger;
        active = deliver(); // receiver wins the next cold startup before the bridge
        assert active != null && active.attempt == 2;
        load().finish(active, true);
        expect(query(b), "fired", 17);

        String c = id();
        due = now + 3_600_000L;
        expect(plan(c, 18, due), "armed", 18);
        original = alarm;
        exact = false;
        assert load().restore(false) == null && alarm == null;
        expect(query(c), "permission", 18);
        now = due + 60_000L;
        exact = true;
        missed = load().restore(true);
        assert missed != null && missed.trigger == original.trigger;
        active = begin(missed);
        assert active != null && begin(original) == null;
        load().finish(active, true);
        expect(query(c), "fired", 18);

        String d = id();
        exact = false;
        expect(plan(d, 19, now + 10_000L), "permission", 19);
        now += 20_000L;
        exact = true;
        assert load().restore(true) == null && alarm == null; // never confirmed
        expect(query(d), "failed", 19);

        expect(plan(id(), 20, now + 3_600_000L), "armed", 20);
        now = alarm.trigger;
        alarm = null;
        missed = load().recover(false);
        assert missed != null;
        expect(plan(id(), 21, 0), "cancelled", 21);
        assert begin(missed) == null && alarm == null;
    }
    public static void main(String[] args) throws Exception { new AlarmProbe().run(); }
}
'''

def main():
    manifest = ET.parse(MAIN / 'AndroidManifest.xml')
    assert any(node.get(ANDROID + 'name') == 'android.permission.SCHEDULE_EXACT_ALARM'
               for node in manifest.findall('uses-permission'))
    receiver = next(node for node in manifest.findall('application/receiver')
                    if node.get(ANDROID + 'name') == '.FreezeAlarmReceiver')
    assert receiver.get(ANDROID + 'exported') == 'false'
    assert {action.get(ANDROID + 'name').split('.')[-1] for action in receiver.iter('action')} == {
        'BOOT_COMPLETED', 'MY_PACKAGE_REPLACED', 'TIME_SET', 'TIMEZONE_CHANGED',
        'SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED'}
    bridge = (JAVA / 'HttpShellService.java').read_text()
    assert 'if (!freezePlan && qt != null' in bridge
    assert bridge.index('result = "[UNAUTHORIZED]"') < bridge.index('FreezeAlarmReceiver.request(')
    running = bridge.split('private String appTaskRunning(', 1)[1].split('showRunningNotification(', 1)[0]
    assert 'isTaskActive = true;' in running and 'HarnessService.onTaskStateChanged(ctx, true)' in running
    source = (JAVA / 'FreezeAlarmReceiver.java').read_text()
    assert source.index('.begin(candidate.id') < source.index('File.createTempFile(') < source.index('.finish(entry, false)')
    assert 'device.load().recover(false)' in source and 'dispatch(device, missed)' in source
    for text in ['setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP', 'canScheduleExactAlarms()',
                 'FLAG_IMMUTABLE', 'FLAG_NO_CREATE', 'FLAG_ONE_SHOT', 'goAsync()', 'result.finish()',
                 'idle-freezer.sh scheduled ', '"OK: scheduled"::equals', 'process.exitValue() == 0']:
        assert text in source, text
    for text in ['newWakeLock', 'startActivity', 'startService', '.vibrate(', 'schedule.run(', 'start.sh']:
        assert text not in source, text
    with tempfile.TemporaryDirectory(prefix='dsha-alarm-') as tmp:
        probe = Path(tmp) / 'AlarmProbe.java'
        probe.write_text(PROBE)
        subprocess.run(['javac', '--release', '17', '-d', tmp, str(JAVA / 'FreezeAlarmPlan.java'),
                        str(probe)], check=True, timeout=30)
        subprocess.run(['java', '-ea', '-cp', tmp, 'com.deepseekharness.app.AlarmProbe'], check=True, timeout=20)


if __name__ == '__main__':
    main()
