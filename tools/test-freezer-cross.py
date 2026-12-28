#!/usr/bin/env python3
"""Side-by-side checkouts: Host -> Java alarm state machine -> shell policy, no phone or bridge."""
from pathlib import Path
import runpy
import subprocess
import unittest

REPO = Path(__file__).resolve().parents[1]
APK_PLAN = REPO.parent / 'magisk-apk/app/src/main/java/com/deepseekharness/app/FreezeAlarmPlan.java'

JAVA = r'''package com.deepseekharness.app;
import java.io.*;
class InMemory implements FreezeAlarmPlan.Device {
    boolean registered;
    String disk;
    public long now() { return 2000000000000L; }
    public boolean enabled() { return true; }
    public boolean exact() { return true; }
    public boolean registered() { return registered; }
    public void cancel() { registered = false; }
    public void arm(FreezeAlarmPlan.Entry e) {
        if (registered || e.trigger != now() + 1500000L) throw new AssertionError();
        registered = true;
    }
    public void save(String text) { disk = text; }
    public static void main(String[] args) {
        var device = new InMemory();
        for (String request : args) {
            // Recreate the controller between a write and a lost-ACK status query.
            System.out.println(new FreezeAlarmPlan(device, device.disk).request(request));
        }
    }
}'''

NODE = r'''
const fs = require('node:fs')
const path = require('node:path')
const { execFileSync } = require('node:child_process')
const { monitor } = require('./rootfs-overlay/root/.dsh/dsha-freezer.cjs')
const { atomic } = require('./rootfs-overlay/root/.dsh/freezer-bridge.cjs')
const dir = process.argv[1]
const t = 2000000000000
const ctx = { on: () => () => {}, schedule: { runtime: { requestDrive() {} },
  catalog: async () => [{ id: 'test', status: 'active', scheduledAt: new Date(t + 1800000).toISOString() }] } }
let write, reads = 0
const dispose = monitor(ctx, { dir, known: true, now: () => t,
  observe: () => ({ inspect: () => ({ active: 0, reason: 'ok', ttys: [] }), dispose() {} }),
  send: async (action, p) => {
    const base = `/app/freeze/${action}?v=1&request_id=${p.request_id}`
    if (action === 'plan') {
      if (write) throw new Error('duplicate registration')
      write = base + `&version=${p.version}&due_ms=${p.due_ms}`
      return undefined
    }
    const out = execFileSync('java', ['-cp', path.dirname(dir), 'com.deepseekharness.app.InMemory', write, base],
      { encoding: 'utf8', timeout: 5000 })
    reads++
    return JSON.parse(out.trim().split('\n')[1])
  }
})
let requested = false
const timer = setInterval(() => {
  const state = fs.readFileSync(`${dir}/state`, 'utf8').trim().split(' ')
  if (state[11] !== 'ok') return
  if (!requested) {
    requested = true
    atomic(`${dir}/request`, [...state.slice(0, 4), 'request-test-1'].join(' '))
  } else if (state[12] === 'request-test-1' && reads === 2) {
    clearInterval(timer)
    console.log(fs.readFileSync(`${dir}/reply`, 'utf8').trim())
    dispose()
  }
}, 10)
'''


class CrossTest(unittest.TestCase):
    @unittest.skipUnless(APK_PLAN.is_file(), 'requires the companion magisk-apk checkout')
    def test_alarm_and_guard(self):
        fixture = runpy.run_path(str(REPO / 'tools/test-idle-freezer.py'))['FreezerFixture']()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        probe = fixture.root / 'InMemory.java'
        probe.write_text(JAVA)
        subprocess.run(['javac', '--release', '17', '-d', str(fixture.root), str(APK_PLAN), str(probe)],
                       check=True, timeout=25)
        line = subprocess.check_output(['node', '-e', NODE, str(fixture.guard)], cwd=REPO, text=True, timeout=15)
        fields = line.split()
        self.assertEqual(len(fields), 14)
        self.assertEqual(fields[8:13], ['2000001800', '2000000000000', '2000000000000', 'ok', 'request-test-1'])
        # Only translate PID/start and simulate enough idle time. All wire fields
        # (particularly milliseconds vs seconds and the 13-digit version) stay intact.
        fields[1:3] = ['55555', '991']
        fields[7] = str(fixture.epoch - 1900)
        for file in ('state', 'reply'):
            (fixture.guard / file).write_text(' '.join(fields) + '\n')
        self.assertIn('code=frozen', fixture.run_shell())
        fixture.setup = fixture.setup.replace('echo 2000000000;', 'echo 2000001500;')
        fixture.run_shell(f'do_wake scheduled {fields[9]} {fields[8]}')
        self.assertIn('-CONT 55555', fixture.events.read_text())


if __name__ == '__main__':
    unittest.main()
