#!/usr/bin/env python3
"""Use the packaged clients against an inert loopback recorder, never the phone."""
import base64
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import parse_qs, urlsplit

ROOT = Path(__file__).resolve().parents[1]
START = (ROOT / 'scripts/start.sh').read_text()


def heredoc(marker):
    return START.split("<< '" + marker + "'", 1)[1].split('\n', 1)[1].split('\n' + marker, 1)[0] + '\n'


class FakeBridge(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):
        t = self.server.fixture
        path = urlsplit(self.path)
        q = {k: v[0] for k, v in parse_qs(path.query, keep_blank_values=True).items()}
        t.calls.append((path.path, q))
        t.assertEqual(self.headers.get('X-Token'), 'fixture')
        reply = dict(protocol=2, execution_protocol=1, category=q.get('category'), request_id=q.get('request_id'))
        if path.path == '/app/guard/ready':
            reply = dict(protocol=2, execution_protocol=1, guard_version=2, mode=t.mode)
        elif path.path == '/confirm/submit':
            reply['result'] = 'NO' if t.mode == 'deny' else 'YES'
            if t.mode == 'legacy':
                del reply['execution_protocol']
        elif path.path == '/confirm/cancel':
            reply['result'] = 'CANCELLED'
        elif path.path == '/confirm/status':
            reply.update(result='YES', execution_state='RUNNING' if t.mode == 'lost' else 'SUCCEEDED')
            if t.mode in ('CANCELLED', 'POLICY_BLOCKED'):
                reply.update(state=t.mode, result=t.mode, execution_state='NOT_STARTED')
        elif path.path == '/app/diagnostic/execute':
            if t.mode in ('lost', 'CANCELLED', 'POLICY_BLOCKED'):
                return
            reply.update(exit_code=7, stdout='b2sK', stderr='ZXJyCg==')
        elif path.path == '/app/storage/execute':
            t.batch = q['request_id']
            return  # lose receipt after mount
        elif path.path in ('/app/storage/status', '/app/storage/release'):
            reply['result'] = 'STATE=BASE\nMOUNTED=0'
            if t.mode == 'busy':
                reply['result'] = 'STATE=RELEASING\nMOUNTED=1'
            elif t.mode == 'global':
                reply['result'] = 'STATE=GLOBAL\nMOUNTED=1\nGLOBAL_ENABLED=1'
            elif t.batch:
                batch = 'stale' if t.mode == 'stale' else t.batch
                reply['result'] = 'STATE=TEMPORARY\nMOUNTED=1\nREMAINING_SEC=590\nBATCH_ID=' + batch
        else:
            raise AssertionError(path.path)
        self.send_response(200)
        self.end_headers()
        self.wfile.write(json.dumps(reply).encode())


class ExecutionTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        server = HTTPServer(('127.0.0.1', 0), FakeBridge)
        self.assertNotIn(server.server_port, (3080, 3095))
        server.fixture = self
        thread = threading.Thread(target=server.serve_forever, args=(0.05,), daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(thread.join, 2)
        self.addCleanup(server.shutdown)
        (root / '.dsh').mkdir()
        (root / '.dsh/.bridge_token').write_text('fixture')
        (root / 'dsh-bin').mkdir()
        for marker, filename in [('CONFIRM_EOF', 'dsh-confirm.sh'), ('ACTION_CLIENT_EOF', 'dsh-bin/dsha-action.py')]:
            body = heredoc(marker).replace('/root/', str(root) + '/').replace(':3095', ':' + str(server.server_port))
            self.assertNotIn(':3095', body)
            (root / filename).write_text(body)
            (root / filename).chmod(0o755)
        self.root = root
        self.port = server.server_port

    def call(self, mode, name, *args):
        self.calls, self.mode, self.batch = [], mode, ''
        path = self.root / name
        path.write_text(heredoc('ACTION_WRAPPER_EOF').replace('/root/', str(self.root) + '/'))
        env = dict(PATH='/usr/bin:/bin', DSH_APPROVAL_ROOT_SESSION_ID='main', DSH_SESSION_ID='child',
                   DSH_APPROVAL_PROOF='fixture-proof', DSH_CONFIRM_HTTP_CLIENT='python3')
        if mode == 'missing':
            del env['DSH_SESSION_ID']
        result = subprocess.run(['/bin/bash', path, *args], env=env, capture_output=True, timeout=10)
        ids = set()
        for endpoint, q in self.calls:
            if 'request_id' in q:
                ids.add(q['request_id'])
                self.assertEqual((q['root_session_id'], q['session_id']), ('main', 'child'))
            if endpoint.endswith('/execute'):
                self.assertEqual(set(q), {'request_id','category','session_id','root_session_id','execution_protocol'})
        self.assertLessEqual(len(ids), 1)
        self.assertLessEqual(sum(path.endswith('/execute') for path, _ in self.calls), 1)
        return result

    def test_diagnostic_argv_streams_and_receipts(self):
        r = self.call('ok', 'getprop', 'ro.product.model')
        self.assertEqual((r.returncode, r.stdout, r.stderr), (7, b'ok\n', b'err\n'))
        q = self.calls[0][1]
        self.assertEqual(q['category'], 'host_exec')
        self.assertEqual(q['source_proof'], 'fixture-proof')
        self.assertEqual(json.loads(base64.urlsafe_b64decode(q['host_payload'] + '==')), ['getprop','ro.product.model'])
        r = self.call('lost', 'dumpsys', 'battery')
        self.assertNotEqual(r.returncode, 0)
        self.assertIn('结果未知', r.stderr.decode())
        self.assertEqual([p for p, _ in self.calls], ['/confirm/submit','/app/diagnostic/execute','/confirm/status'])

    def test_bridge_handshake(self):
        guide = self.root / 'dsha-device-shell-guide/lib/index.js'
        guide.parent.mkdir(parents=True)
        guide.write_text('// DSHA-ORIGIN-1')
        script = heredoc('GUARD_READY_EOF').replace('/root/', str(self.root) + '/').replace(':3095', ':' + str(self.port))
        self.assertNotIn(':3095', script)
        for self.mode in ('legacy', 'restricted'):
            for mode in ('legacy', 'restricted'):
                self.calls = []
                r = subprocess.run([sys.executable, '-I', '-c', script, mode], timeout=8)
                self.assertEqual(r.returncode == 0, mode == self.mode)

    def test_controlled_actions(self):
        for argv in ('logcat -d -t 40 -s ActivityManager:W *:S', 'settings put system screen_brightness 100',
                     'am force-stop example.app', 'pm list packages -3', 'dumpsys activity top'):
            self.call('ok', *argv.split())
            q = self.calls[0][1]
            self.assertEqual(json.loads(base64.urlsafe_b64decode(q['host_payload']+'==')), argv.split())
        for mode in ('CANCELLED', 'POLICY_BLOCKED'):
            for args in (('dumpsys', 'power'), ('dsha-storage', 'mount', '读取 Download/feedlist.csv')):
                r = self.call(mode, *args)
                self.assertNotEqual(r.returncode, 0)
                self.assertIn('未执行', r.stderr.decode())
                self.assertIn(mode, r.stderr.decode())

    def test_unsupported_and_denied(self):
        self.assertNotEqual(self.call('ok', 'xdg-open', 'https://example.com').returncode, 0)
        self.assertFalse(self.calls)
        for argv in (('input', 'tap', '1', '2'), ('screencap', '-p'),
                     ('logcat', '-t', '10'), ('logcat', '-d', '-c'), ('nsenter', '-t', '1', '-m', 'sh')):
            self.assertEqual(self.call('ok', *argv).returncode, 7)
            self.assertEqual(json.loads(base64.urlsafe_b64decode(self.calls[0][1]['host_payload'] + '==')), list(argv))
        for mode in ('legacy', 'deny', 'missing'):
            self.assertNotEqual(self.call(mode, 'dumpsys', 'battery').returncode, 0)
            self.assertFalse(any(p.endswith('/execute') for p, _ in self.calls))

    def test_lost_storage_response_needs_request_and_live_batch(self):
        for mode in ('ok', 'lost', 'stale'):
            r = self.call(mode, 'dsha-storage', 'mount', '测试')
            self.assertEqual(r.returncode == 0, mode == 'ok', r.stderr)
            self.assertEqual([p for p, _ in self.calls], ['/app/storage/status','/confirm/submit',
                            '/app/storage/execute','/confirm/status','/app/storage/status'])
        self.assertNotEqual(self.call('busy', 'dsha-storage', 'release').returncode, 0)
        self.assertEqual(self.call('global', 'dsha-storage', 'mount').returncode, 0)
        self.assertEqual(self.calls, [('/app/storage/status', {})])


class LaunchTests(unittest.TestCase):
    def test_wrapper_install_round_trip(self):
        # Only install scripts into this fixture. Never execute the saved binary or a host wrapper.
        body = START[START.index('install_action_clients() {'):START.index('# pnpm 安全包装器')]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            wrappers = root / 'root/dsh-bin'
            wrappers.mkdir(parents=True)
            binary = root / 'usr/bin/nsenter'
            binary.parent.mkdir(parents=True)
            binary.write_text('inert-fixture')
            binary.chmod(0o755)
            for mode in ('restricted', 'legacy', 'restricted'):
                subprocess.run(['/bin/sh', '-c', body], check=True, timeout=10,
                               env=dict(PATH='/usr/bin:/bin', ROOTFS=tmp, DSH_BIN=str(wrappers), DSHA_ROOT_MODE=mode))
                expected = heredoc('LOCAL_WRAPPER_EOF' if mode == 'legacy' else 'ACTION_WRAPPER_EOF')
                for name in ('nsenter', 'am', 'pm', 'cmd', 'input', 'screencap', 'dumpsys', 'getprop', 'logcat', 'settings'):
                    self.assertEqual((wrappers/name).read_text(), expected)
                self.assertEqual(binary.read_text(), expected)
                self.assertEqual((root/'root/.dsh-real/nsenter').read_text(), 'inert-fixture')
                self.assertEqual((wrappers/'dsha-storage').read_text(), heredoc('ACTION_WRAPPER_EOF'))

    def test_stage_selection(self):
        self.assertEqual(START, (ROOT / 'magisk-module/scripts/start.sh').read_text())
        body = START.split('# DSHA-MODE-BEGIN', 1)[1].split('\n',1)[1].split('# DSHA-MODE-END')[0]
        body = body[:body.index('check_guard_bridge() {')] + body[body.index('record_root_mode() ('):]
        body = body.replace('! check_guard_bridge;', '! :;')
        launch = START[START.index('if ! record_root_mode;'):START.index('chroot "$ROOTFS" "$@" /usr/bin/setsid')]
        with tempfile.TemporaryDirectory() as tmp:
            pref = Path(tmp) / 'dsha-root-mode-v1'
            active = Path(tmp) / 'guard-active-v1'
            (Path(tmp) / 'guard-stage').write_text('2')
            cmd = (body + launch).replace('/data/user/0/com.dsha.fr/no_backup', tmp).replace('/data/adb/dsha', tmp)
            self.assertNotIn('check_guard_bridge', cmd)
            self.assertNotIn('chroot "', cmd)
            for value in (None, 'legacy', 'restricted', 'bad', 'legacy\n', 'legacy\x00', 'symlink'):
                if value == 'symlink':
                    other = Path(tmp) / 'other'; other.write_text('legacy')
                    pref.unlink(); pref.symlink_to(other)
                elif value is not None:
                    pref.write_text(value)
                p = subprocess.run(['/bin/sh','-c', cmd+'echo "$@"'], capture_output=True, text=True,
                                   env=dict(PATH='/usr/bin:/bin', DSHA_ROOT_MODE='legacy'))
                if value not in (None, 'legacy', 'restricted'):
                    self.assertNotEqual(p.returncode, 0)
                    self.assertEqual(active.read_text(), 'restricted')
                    continue
                self.assertEqual(p.returncode, 0, p.stderr)
                self.assertEqual(active.read_text(), value or 'restricted')
                self.assertEqual(active.stat().st_mode & 0o777, 0o600)
                if value == 'legacy':
                    self.assertEqual(p.stdout.strip(), '')
                    continue
                stage = value or ''
                mask = '-sys_module,-sys_rawio,-sys_boot,-sys_admin,-sys_chroot'
                self.assertIn('--bounding-set=' + mask, p.stdout)
                if not stage:
                    mask = '-sys_module,-sys_rawio,-sys_boot'
                if os.getuid() == 0 and Path('/usr/bin/setpriv').exists():
                    # Only a throwaway child; no chroot, Android operation or daemon startup.
                    probe = subprocess.run(['/usr/bin/setpriv','--no-new-privs','--bounding-set=' + mask,
                            '--inh-caps=-all','--ambient-caps=-all','--',sys.executable,'-I','-c', PROBE,stage],
                            capture_output=True, text=True)
                    self.assertEqual(probe.returncode, 0, probe.stderr)
                    print(probe.stdout.strip())


PROBE = """
import ctypes, os, sys
lib = ctypes.CDLL(None)
h = (ctypes.c_uint32 * 2)(0x20080522, 0)
d = (ctypes.c_uint32 * 6)()
assert lib.capget(h, d) == 0 and lib.prctl(39,0,0,0,0) == 1 and os.getuid() == 0
bits = [16,17,22] + ([18,21] if sys.argv[1] else [])
for bit in bits:
    assert lib.prctl(23,bit,0,0,0) == 0 and not ((d[0] | d[1]) & (1 << bit))
assert d[2] == d[5] == 0
print('Temporary child: removed',len(bits),'effective',hex(d[0] | d[3] << 32),'permitted',hex(d[1] | d[4] << 32))
"""

if __name__ == '__main__':
    unittest.main()
