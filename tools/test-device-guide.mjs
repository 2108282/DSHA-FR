/** Exercise only the generated patch, test skills and an inert stdio server. Never start DSHA. */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const repo = fileURLToPath(new URL('../', import.meta.url));
const startup = readFileSync(join(repo, 'scripts/start.sh'), 'utf8');
const patchFile = '/opt/dsh-app/phone/phone.patch.yml';
const from = startup.indexOf("cat << 'PHONE_PATCH_EOF'");
const to = startup.indexOf(`chmod 644 "$ROOTFS${patchFile}"`, from);
assert.ok(from >= 0 && to > from);
const snippet = startup.slice(from, to);
const client = '/usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/dsh-mcp-client';

test('phone skills describe the native tools, intent kinds and UI tools separately', () => {
  // PhoneToolCatalog.kt lives on the separate magisk-apk branch, not in the CI checkout.
  const skills = join(repo, 'rootfs-overlay/root/dsha-device-shell-guide/skills');
  const read = name => readFileSync(join(skills, name, 'SKILL.md'), 'utf8');
  const entries = text => [...text.matchAll(/^- `([a-z_]+)`：/gm)].map(m => m[1]).sort();
  const [native, intents] = read('dsha-phone').split('## intent.kind');
  assert.deepEqual(entries(native), [
    'apps', 'calendar', 'clipboard', 'contacts', 'intent', 'media', 'messages', 'notify', 'open',
  ]);
  assert.deepEqual(entries(intents), [
    'accounts', 'alarm', 'calendar', 'call', 'dial', 'navigate', 'operation_status', 'settings',
    'share', 'sms_draft', 'sms_send', 'timer',
  ]);
  assert.deepEqual(entries(read('dsha-ui')), [
    'collect', 'handoff', 'key', 'screen', 'scroll', 'tap', 'tap_xy', 'type',
  ]);
});

function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'dsha-guide-'));
  t.after(() => {
    assert.equal(dirname(root), resolve(tmpdir()));
    rmSync(root, { recursive: true });
  });
  mkdirSync(dirname(join(root, patchFile)), { recursive: true });
  return root;
}

function render(root, modulePath) {
  // Simulate only the chroot boundary; run the actual JS probe against a chosen package.
  const body = snippet.replace(JSON.stringify(client), JSON.stringify(modulePath))
    .replace('chroot "$ROOTFS" /usr/bin/env', '/usr/bin/env')
    .replace('/usr/local/bin/node -e', '"$NODE" -e');
  assert.ok(!body.includes('chroot '));
  execFileSync('/bin/sh', ['-eu', '-s'], { input: body, timeout: 8000,
    env: { ROOTFS: root, RUN_DIR: root, NODE: process.execPath, PATH: '/usr/bin:/bin' } });
  return readFileSync(join(root, patchFile), 'utf8');
}

test('old pass-through schemas, unavailable clients and opt-outs keep the original patch', t => {
  const root = fixture(t);
  const stub = join(root, 'client.cjs');
  const original = render(root, stub);
  assert.doesNotMatch(original, /toolLoading/);
  assert.match(original, /toolCallTimeoutMs: 660000/);
  writeFileSync(stub, 'exports.Config = input => input;');
  assert.equal(render(root, stub), original);
  writeFileSync(stub, 'exports.Config = input => ({toolLoading: "eager", ...input});');
  assert.equal(render(root, stub), original + '        toolLoading: on-demand\n');
  for (const flag of ['phone_tools_eager', 'phone_control_disabled']) {
    writeFileSync(join(root, flag), '');
    assert.equal(render(root, stub), original);
    rmSync(join(root, flag));
  }
});

const mockServer = `
  require('node:readline').createInterface({input:process.stdin}).on('line', line => {
    const {id, method, params} = JSON.parse(line);
    if (id === undefined) return;
    const result = method === 'initialize'
      ? {protocolVersion:params.protocolVersion, capabilities:{tools:{}}, serverInfo:{name:'fixture',version:'1'}}
      : {tools:['calendar','screen'].map(name => ({name,description:'fixture '+name,inputSchema:{type:'object'}}))};
    if (method !== 'initialize' && method !== 'tools/list') process.exit(1);
    console.log(JSON.stringify({jsonrpc:'2.0',id,result}));
  });`;

test('official DSH: bundled skills, project isolation and agent-local MCP loading',
  { skip: !process.env.DSH_INSTALL_DIR && 'set DSH_INSTALL_DIR to test the installed DSH' }, async t => {
    const root = fixture(t);
    const runtime = createRequire(resolve(process.env.DSH_INSTALL_DIR, 'package.json'));
    const dsh = name => runtime('@deepseek-ai/dsh-' + name);
    const { Context } = runtime('@deepseek-ai/cordis');
    const ctx = new Context();
    const fibers = [];
    const mount = async (plugin, config = {}) => fibers.push(await ctx.plugin(plugin, config));
    const bundled = startup.match(/DSH_BUNDLED_SKILL_DIR=(\S+)/)[1];
    const previous = process.env.DSH_BUNDLED_SKILL_DIR;
    process.env.DSH_BUNDLED_SKILL_DIR = join(repo, 'rootfs-overlay', bundled);
    try {
      await mount(dsh('session-data').SessionDataService);
      await mount(dsh('session-projection').SessionProjectionRegistry);
      await mount(dsh('system-prompt').SystemPrompt);
      await mount(dsh('tools').ToolsService);
      await mount(dsh('tool-registry-native'));
      await mount(dsh('skill').SkillRegistry);
      const homes = { dshHome: join(root, 'dsh'), agentsHome: join(root, 'agents') };
      await mount(dsh('skill-filesystem'), { ...homes, watch: false });
      await mount(await import('../rootfs-overlay/root/dsha-device-shell-guide/lib/index.js'));
      const skills = ctx.get('skills');
      const names = ['dsha-device', 'dsha-phone', 'dsha-ui'];
      const summaries = await skills.list();
      assert.deepEqual(summaries.map(s => s.name), names);
      for (const item of summaries) {
        assert.equal(item.source, 'bundled');
        assert.ok(item.description.length <= 100 && !('content' in item));
        assert.ok((await skills.get(item.name)).content.length > 100);
      }
      const project = join(root, 'project');
      mkdirSync(join(project, '.dsh/skills'), { recursive: true });
      writeFileSync(join(project, '.dsh/skills/example.md'), '---\nname: example\ndescription: project only\n---\nExample');
      assert.deepEqual((await skills.list({cwd:project})).map(s => s.name), [...names, 'example']);
      assert.deepEqual((await skills.list({cwd:root})).map(s => s.name), names);
      mkdirSync(homes.dshHome, { recursive: true });
      writeFileSync(join(homes.dshHome, 'AGENTS.md'), 'fixture-global');
      writeFileSync(join(project, 'AGENTS.md'), 'fixture-project');
      const baseline = cwd => dsh('agent-instructions').loadBaselineInstructions({ ...homes, cwd, maxBytes: 65536 });
      assert.match((await baseline(project)).text, /fixture-global[\s\S]+fixture-project/);
      assert.doesNotMatch((await baseline(root)).text, /fixture-project/);

      const configText = render(root, runtime.resolve('@deepseek-ai/dsh-mcp-client'));
      const [{insert:[{config}]}] = runtime('yaml').parse(configText.replace('!!js process.execPath', JSON.stringify(process.execPath)));
      assert.equal(config.toolLoading, 'on-demand');
      assert.equal(config.serverName, 'phone');
      await mount(dsh('mcp-client'), { ...config, args: ['-e', mockServer], failOnStartupError: true,
        reconnect: {enabled:false}, startupTimeoutMs: 3000 });
      const agent = {};
      const assemble = scope => ctx.get('systemPrompt').assemble({scope});
      const first = await assemble(agent);
      const loader = 'mcp__phone__load_tools';
      assert.deepEqual(first.tools.map(x => x.name), [loader]);
      assert.match(first.sections.find(s => s.name === 'mcp:phone:tools').text, /calendar: fixture calendar/);
      assert.equal(first.sections.filter(s => s.name === 'dsh:device-shell-guide').length, 1);
      const load = tools => ctx.get('tools').get(loader, agent).execute({ tools }, { agent });
      await assert.rejects(load(['screen', 'unknown']), /does not offer/);
      assert.deepEqual((await assemble(agent)).tools.map(x => x.name), [loader]);
      await load(['calendar']);
      assert.match(await load(['calendar']), /Already loaded/);
      assert.deepEqual((await assemble(agent)).tools.map(x => x.name).sort(), ['mcp__phone__calendar', loader]);
      assert.deepEqual((await assemble({})).tools.map(x => x.name), [loader]);
    } finally {
      if (previous === undefined) delete process.env.DSH_BUNDLED_SKILL_DIR;
      else process.env.DSH_BUNDLED_SKILL_DIR = previous;
      for (const fiber of fibers.reverse()) await fiber.dispose();
    }
  });
