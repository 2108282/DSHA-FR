#!/usr/bin/env python3
"""Approval origins with isolated plugin fixtures and a local, inert HTTP recorder."""
import json
import os
from pathlib import Path
import shlex
import subprocess
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import parse_qs, urlsplit

ROOT = Path(__file__).resolve().parents[1]


class ApprovalSourceTest(unittest.TestCase):
    def test_guide_uses_node_path_only_for_fallback(self):
        probe = r'''
import assert from 'node:assert/strict';
import { apply, name } from './lib/index.js';
let step, prompt;
apply({
  inject(keys, fn) {
    if (keys.includes('systemPrompt') && !process.env.NODE_PATH) {
      fn({systemPrompt: {section(value) { prompt = value; }}, effect: setup => setup()});
    }
  },
  on(key, fn) { if (key === 'agent/pre-step') step = fn; },
});
const decision = {kind: 'enter', messages: [{}]};
const result = await step({agent: {session: {}}, step: 1}, () => decision);
const core = process.env.NODE_PATH ? result.messages[0].content[0].text : prompt.text;
assert.ok(core.length < 1000, 'Only core safety and routing should be resident');
if (!process.env.NODE_PATH) {
  assert.equal(prompt.name, 'dsh:device-shell-guide');
  assert.equal(result, decision);
} else {
  assert.equal(result.messages.length, 2);
  assert.equal(result.messages[0].source.plugin, name);
  assert.equal(result.messages[0].role, 'user');
}
'''
        with tempfile.TemporaryDirectory() as tmp:
            package = Path(tmp) / 'runtime/@deepseek-ai/dsh-llm'
            package.mkdir(parents=True)
            (package / 'index.js').write_text("exports.createUserMessage = data => ({...data, role: 'user'});")
            for tree in (ROOT, ROOT / 'lite-update'):
                for path in ('', str(Path(tmp) / 'runtime')):
                    subprocess.run(['node', '--input-type=module', '-e', probe], check=True,
                                   cwd=tree / 'rootfs-overlay/root/dsha-device-shell-guide',
                                   env=dict(os.environ, NODE_PATH=path))

    def test_plugin_resolves_request_local_root_and_child_labels(self):
        plugin = ROOT / 'rootfs-overlay/root/dsha-device-shell-guide/lib/index.js'
        probe = r'''
const assert = require('node:assert/strict');
(async () => {
  const plugin = await import(require('node:url').pathToFileURL(process.argv[1]));
  let contributor;
  const roots = new Map(), values = new Map();
  const ctx = {
    inject(keys, fn) {
      if (keys.includes('shellEnv')) fn({
        shellEnv: {
          register(value) {
            for (const key of Object.keys(value.variables)) {
              if (!key.startsWith("DSH_") || !/^[A-Z][A-Z0-9_]*$/.test(key.slice(4))) {
                throw new Error(`bash env contributor "${value.name}" declared invalid key "${key}"`);
              }
            }
            contributor = value;
          },
        },
        subagents: { rootOf(agent) { if (!roots.has(agent)) throw Error('missing owner'); return roots.get(agent); } },
        sessionProjections: { stateOf(session, key) { return values.get(session)[key]; } },
      });
    },
    on() {},
  };
  plugin.apply(ctx);
  const make = id => ({ session: { header: { id }, isOwnSeq: seq => seq === 10 } });
  const main = make('root-A'), child = make('child-A'), nested = make('nested-A'), other = make('root-B');
  for (const agent of [main, child, nested]) roots.set(agent, main);
  roots.set(other, other);
  values.set(main.session, { title: '主对话 A' });
  values.set(other.session, { title: '主对话 B' });
  values.set(child.session, { title: '继承的主标题', subagent: { identity: { label: '检查子任务', seq: 10 } } });
  values.set(nested.session, { subagent: { identity: { label: '二级子任务', seq: 10 } } });
  const resolve = agent => contributor.resolve({ agent });
  assert.equal(resolve(main).DSH_APPROVAL_AGENT_TITLE, '');
  assert.equal(resolve(child).DSH_APPROVAL_CONVERSATION_TITLE, '主对话 A');
  assert.equal(resolve(child).DSH_APPROVAL_AGENT_TITLE, '检查子任务');
  assert.equal(resolve(nested).DSH_APPROVAL_ROOT_SESSION_ID, 'root-A');
  assert.equal(resolve(nested).DSH_APPROVAL_AGENT_TITLE, '二级子任务');
  const captured = resolve(child);
  const raw = ['DSHA-ORIGIN-1', 'root-A', 'child-A', '主对话 A', '检查子任务'].join('\0');
  const expected = require('node:crypto').createHmac('sha256', 'b'.repeat(64)).update(raw).digest('base64url');
  assert.equal(captured.DSH_APPROVAL_PROOF, expected);
  assert.notEqual(resolve(nested).DSH_APPROVAL_PROOF, expected);
  assert.ok(!Object.values(captured).includes('b'.repeat(64)));
  assert.equal(process.env.DSHA_ORIGIN_FD, undefined);
  assert.throws(() => require('node:fs').fstatSync(9));
  assert.equal(resolve(other).DSH_APPROVAL_CONVERSATION_TITLE, '主对话 B');
  values.get(main.session).title = '重命名后的主对话';
  assert.equal(resolve(child).DSH_APPROVAL_CONVERSATION_TITLE, '重命名后的主对话');
  assert.equal(captured.DSH_APPROVAL_CONVERSATION_TITLE, '主对话 A');
  // An ordinary fork is its own tree, regardless of its historical parent header.
  other.session.header.parentSession = 'root-A';
  assert.equal(resolve(other).DSH_APPROVAL_ROOT_SESSION_ID, 'root-B');
  values.get(child.session).subagent.identity = { label: '继承的任务', seq: 1 };
  assert.equal(resolve(child).DSH_APPROVAL_AGENT_TITLE, '未命名子代理');
  values.get(main.session).title = '\u202e第一行\n第二行\t & "内容"';
  assert.equal(resolve(main).DSH_APPROVAL_CONVERSATION_TITLE, '第一行 第二行 & "内容"');
  values.get(main.session).title = '😀'.repeat(250);
  assert.equal(Array.from(resolve(main).DSH_APPROVAL_CONVERSATION_TITLE).length, 201);
  values.get(main.session).title = null;
  assert.equal(resolve(main).DSH_APPROVAL_CONVERSATION_TITLE, '未命名对话');
  assert.equal(Object.keys(resolve(make('orphan'))).length, 0);
  assert.equal(Object.keys(contributor.resolve({})).length, 0);
})().catch(error => { console.error(error); process.exitCode = 1; });
'''
        with tempfile.TemporaryDirectory() as tmp:
            key = Path(tmp) / 'fixture-key'
            key.write_text('b' * 64)
            key.chmod(0o600)
            # Simulate the launcher/supervisor FD handoff, not a key in the guest environment.
            subprocess.run(['/bin/sh', '-c', 'exec node -e "$1" "$2" 9<"$3"',
                            'fixture', probe, str(plugin), str(key)], check=True,
                           env={'PATH': os.environ['PATH'], 'DSHA_ORIGIN_FD': '9'})

    def test_all_http_clients_preserve_origin_and_command(self):
        paths = [ROOT / 'rootfs-overlay/root/dsh-confirm.sh', ROOT / 'scripts/start.sh',
                 ROOT / 'magisk-module/scripts/start.sh']
        # The sibling APK checkout is optional when this test runs in standalone CI.
        apk = ROOT.parent / 'DSHA_repo'
        if apk.is_dir():
            paths += [apk / 'scripts/start.sh', apk / 'app/src/main/assets/rootfs-confirm-install.sh']
        magisk_apk = ROOT.parent / 'magisk-apk'
        if magisk_apk.is_dir():
            paths.append(magisk_apk / 'app/src/main/assets/rootfs-confirm-install.sh')
        requests = []

        class Recorder(BaseHTTPRequestHandler):
            def do_GET(self):
                requests.append((parse_qs(urlsplit(self.path).query, keep_blank_values=True), self.headers.get('X-Token')))
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b'{"protocol":2,"result":"NO"}')

            def log_message(self, *args):
                pass

        server = HTTPServer(('127.0.0.1', 0), Recorder)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            for path in paths:
                source = path.read_text()
                text = source.split('approval_http() {', 1)[1].split('\n}\n', 1)[0]
                # Redirect only the inert transport fixture, never contact the real bridge.
                text = text.replace('127.0.0.1:3095', '127.0.0.1:' + str(server.server_port))
                text = text.replace('port:3095', 'port:' + str(server.server_port))
                function = 'approval_http() {' + text + '\n}\n'
                self.assertIn('ROOT_SESSION_ID=${DSH_APPROVAL_ROOT_SESSION_ID:-}', source)
                self.assertIn('SESSION_ID=${DSH_SESSION_ID:-}', source)
                self.assertIn('"root_session_id=$ROOT_SESSION_ID"', source)
                self.assertIn('"session_id=$SESSION_ID"', source)
                if apk not in path.parents:
                    self.assertIn('"category=$CATEGORY"', source)
                for client in ('curl', 'python3', 'node'):
                    with self.subTest(path=path, client=client):
                        env = dict(os.environ, BASH_ENV='', DSH_SESSION_ID='child-id',
                                   TOKEN='fixture-token', DSH_CONFIRM_HTTP_CLIENT=client,
                                   DSH_APPROVAL_ROOT_SESSION_ID='root-id',
                                   DSH_APPROVAL_CONVERSATION_TITLE='主对话 & + % "标题" 😀',
                                    DSH_APPROVAL_AGENT_TITLE='子任务\n第二行 & =')
                        args = ['/confirm/submit', 'request_id=' + 'a' * 32,
                                'cmd=inert & "命令" + % $x', 'force=2',
                                'root_session_id=' + env['DSH_APPROVAL_ROOT_SESSION_ID'],
                                'session_id=' + env['DSH_SESSION_ID'],
                                'conversation_title=' + env['DSH_APPROVAL_CONVERSATION_TITLE'],
                                'agent_title=' + env['DSH_APPROVAL_AGENT_TITLE']]
                        result = subprocess.run(['/bin/bash', '--noprofile', '--norc', '-c',
                                                 function + 'approval_http ' + shlex.join(args)],
                                                 env=env, capture_output=True, text=True, timeout=10)
                        self.assertEqual(result.returncode, 0, result.stderr)
                        self.assertEqual(json.loads(result.stdout), {'protocol': 2, 'result': 'NO'})
                        query, token = requests[-1]
                        self.assertEqual(token, 'fixture-token')
                        self.assertEqual(query, {'request_id': ['a' * 32],
                                                'cmd': ['inert & "命令" + % $x'], 'force': ['2'], 'session_id': ['child-id'],
                                                'root_session_id': ['root-id'],
                                                'conversation_title': [env['DSH_APPROVAL_CONVERSATION_TITLE']],
                                                'agent_title': [env['DSH_APPROVAL_AGENT_TITLE']]})
        finally:
            server.shutdown()
            thread.join()
            server.server_close()

    def test_privileged_categories_fail_closed_without_session(self):
        confirm = ROOT / 'rootfs-overlay/root/dsh-confirm.sh'
        for category in ('host_exec', 'storage_mount'):
            env = dict(os.environ, BASH_ENV='', DSH_APPROVAL_ROOT_SESSION_ID='', DSH_SESSION_ID='')
            res = subprocess.run(
                ['/bin/bash', '--noprofile', '--norc', str(confirm), '--category', category, 'nsenter -t 1 -m id'],
                env=env, capture_output=True, text=True, timeout=10,
            )
            self.assertNotEqual(res.returncode, 0, category)
            self.assertIn('拒绝', res.stderr)

        env = dict(os.environ, BASH_ENV='', DSH_APPROVAL_ROOT_SESSION_ID='rootA', DSH_SESSION_ID='sessA')
        bad = subprocess.run(
            ['/bin/bash', '--noprofile', '--norc', str(confirm), '--category', 'unknown_cat', 'id'],
            env=env, capture_output=True, text=True, timeout=10,
        )
        self.assertNotEqual(bad.returncode, 0)
        self.assertIn('非法审批分类', bad.stderr)


if __name__ == '__main__':
    unittest.main()
