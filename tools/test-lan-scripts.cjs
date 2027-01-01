// Run only extracted manager functions against temporary files and stubbed processes.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const { spawnSync } = require('node:child_process');
const repo = path.resolve(__dirname, '..');
const manager = fs.readFileSync(path.join(repo, 'scripts/lan-proxy.sh'), 'utf8');

function managerStderr(stderr) {
  // Some native root shells enable bashdb before -c even for `true`. Keep the
  // safety wrapper/BASH_ENV intact and remove only its exact missing-debugger
  // diagnostic; all manager errors must still fail the stderr assertions.
  return stderr.replace(/^\/bin\/bash: \/usr\/share\/bashdb\/bashdb-main\.inc: No such file or directory\n\/bin\/bash: warning: cannot start debugger; debugging mode disabled\n/, '');
}

function body(name) {
  const start = manager.indexOf(`\n${name}() {`);
  const end = manager.indexOf('\n}\n', start);
  assert.ok(start >= 0 && end > start, name);
  return manager.slice(start, end + 2);
}

function fixture(t) {
  const prefix = path.join(os.tmpdir(), 'dsha-lan-scripts-');
  const directory = fs.mkdtempSync(prefix);
  assert.ok(directory.startsWith(prefix));
  t.after(() => {
    assert.ok(path.resolve(directory).startsWith(path.resolve(prefix)));
    fs.rmSync(directory, { recursive: true, force: true });
  });
  const env = {
    ...process.env, ROOTFS: directory, RUN_DIR: directory,
    ENABLED_FILE: path.join(directory, 'enabled'),
    NATIVE_PID_FILE: path.join(directory, 'native.pid'),
    CONFIG_JS: path.join(directory, 'config.js'),
    RUNTIME_JS: path.join(directory, 'runtime.js'),
    BOUND_HOST_FILE: path.join(directory, 'bound.host'),
    PID_FILE: path.join(directory, 'proxy.pid'),
    LAN_LOG: path.join(directory, 'proxy.log'),
    LAN_TOKEN_FILE: path.join(directory, 'lan.token'),
    TOKEN_FILE: path.join(directory, 'bridge.token'),
  };
  const write = (name, value) => fs.writeFileSync(path.join(directory, name), value);
  write('config.js', ''); write('runtime.js', '');
  const run = (code, setup = '') => {
    const result = spawnSync('bash', ['-c', `
      kill() { return 0; }
      pgrep() { return 1; }
      pkill() { return 0; }
      sleep() { :; }
      chroot() { echo 'unexpected process launch' >&2; return 97; }
      nice() { echo 'unexpected process launch' >&2; return 97; }
      is_running() { return 1; }
      ${code}
      ${setup}
    `], { env, encoding: 'utf8', timeout: 2000 });
    assert.equal(result.error, undefined);
    result.stderr = managerStderr(result.stderr);
    return result;
  };
  return { env, write, run };
}

test('host debugger diagnostics do not hide manager stderr', () => {
  const diagnostic = '/bin/bash: /usr/share/bashdb/bashdb-main.inc: No such file or directory\n'
    + '/bin/bash: warning: cannot start debugger; debugging mode disabled\n';
  assert.equal(managerStderr(diagnostic), '');
  assert.equal(managerStderr(diagnostic + 'manager failed\n'), 'manager failed\n');
  assert.equal(managerStderr('manager failed\n' + diagnostic), 'manager failed\n' + diagnostic);
});

test('retired token operation neither changes LAN/bridge secrets nor sends a signal', t => {
  const f = fixture(t);
  f.write('lan.token', 'old-lan'); f.write('bridge.token', 'old-bridge');
  const result = f.run(body('do_token'), 'set -- token replacement; do_token');
  assert.equal(result.status, 0);
  assert.match(result.stdout, /STATUS:TOKEN_RETIRED/);
  assert.doesNotMatch(result.stdout, /replacement|TOKEN:/);
  assert.equal(fs.readFileSync(f.env.LAN_TOKEN_FILE, 'utf8'), 'old-lan');
  assert.equal(fs.readFileSync(f.env.TOKEN_FILE, 'utf8'), 'old-bridge');
  assert.doesNotMatch(body('do_token'), /pkill|SIGUSR1/);
});

test('wildcard listener waits for LAN without requiring a DSH restart', t => {
  const f = fixture(t);
  f.write('dsh.pid', '123'); f.write('native.pid', '123'); f.write('bound.host', '0.0.0.0'); f.write('proxy.pid', '456');
  const result = f.run(body('do_start'), 'get_lan_host() { :; }; is_running() { return 0; }; do_start');
  assert.equal(result.status, 0);
  assert.match(result.stdout, /STATUS:ALREADY_RUNNING/);
  assert.match(result.stdout, /等待局域网地址/);
  assert.doesNotMatch(result.stdout, /URL:|RESTART_REQUIRED/);
  assert.equal(result.stderr, '');
});

test('only an unloaded adapter generation requires restart; changed LAN IP does not', t => {
  const f = fixture(t);
  f.write('dsh.pid', '123'); f.write('native.pid', '122');
  let result = f.run(body('do_start'), 'get_lan_host() { printf 192.168.1.3; }; do_start');
  assert.equal(result.status, 1);
  assert.match(result.stdout, /STATUS:RESTART_REQUIRED/);
  assert.equal(result.stderr, '');
  f.write('native.pid', '123'); f.write('bound.host', '0.0.0.0'); f.write('proxy.pid', '456');
  result = f.run(body('do_start'), 'get_lan_host() { printf 192.168.1.3; }; is_running() { return 0; }; do_start');
  assert.equal(result.status, 0);
  assert.match(result.stdout, /URL:http:\/\/192\.168\.1\.3:3081\//);
  assert.doesNotMatch(result.stdout, /RESTART_REQUIRED/);
});

test('running native proxy returns a clean URL, not a Token', t => {
  const f = fixture(t);
  f.write('dsh.pid', '123'); f.write('native.pid', '123');
  f.write('bound.host', '0.0.0.0'); f.write('proxy.pid', '456');
  const result = f.run(body('do_start'), 'get_lan_host() { printf 192.168.1.2; }; is_running() { return 0; }; do_start');
  assert.equal(result.status, 0);
  assert.match(result.stdout, /STATUS:ALREADY_RUNNING/);
  assert.match(result.stdout, /URL:http:\/\/192\.168\.1\.2:3081\//);
  assert.doesNotMatch(result.stdout, /token=|TOKEN:/);
});

test('restart invokes both steps and stop no longer exits its caller', t => {
  const f = fixture(t);
  const cases = manager.slice(manager.lastIndexOf('case "$ACTION" in'));
  const result = f.run(cases, '');
  assert.equal(result.status, 1); // unset ACTION remains a usage error
  const run = f.run(`do_stop() { echo STOP; }; do_start() { echo START; }; ACTION=restart;\n${cases}`);
  assert.equal(run.status, 0);
  assert.match(run.stdout, /STOP\nSTART/);
  assert.match(body('do_stop'), /return 0/);
  assert.doesNotMatch(body('do_stop'), /exit 0/);
});

test('Full/Lite helpers and module scripts agree; local auth stays separate from advertisement', () => {
  for (const script of ['start.sh', 'lan-proxy.sh', 'status.sh', 'stop.sh', 'idle-freezer.sh']) {
    assert.equal(fs.readFileSync(path.join(repo, 'scripts', script), 'utf8'),
      fs.readFileSync(path.join(repo, 'magisk-module/scripts', script), 'utf8'));
  }
  for (const helper of ['root/.dsh/dsha-lan-config.js', 'root/.dsh/dsha-lan-proxy.js']) {
    assert.equal(fs.readFileSync(path.join(repo, 'rootfs-overlay', helper), 'utf8'),
      fs.readFileSync(path.join(repo, 'lite-update/rootfs-overlay', helper), 'utf8'));
  }
  const startup = fs.readFileSync(path.join(repo, 'scripts/start.sh'), 'utf8');
  assert.match(startup, /--patch \/root\/\.dsh\/dsha-lan\.patch\.yml/);
  assert.match(startup, /--host 127\.0\.0\.1 \$EXTRA_ARGS/);
  assert.doesNotMatch(startup, /set -- --public-url/);
  assert.match(startup, /local-url "\$PORT" "\$ENTRY_URL"/);
  assert.match(manager, /LAN_DYNAMIC=1/);
  assert.match(manager, /LAN_HOST=0\.0\.0\.0/);
  assert.doesNotMatch(manager, /get_current_token|\.lan_token|\.bridge_token|echo "TOKEN:/);
  const exporter = fs.readFileSync(path.join(repo, 'tools/export-rootfs.sh'), 'utf8');
  assert.ok(exporter.includes('--exclude=./root/.dsh/.auth_url'));
});

test('host mode unifies lan-proxy.log into rootfs and rejects symlink targets', t => {
  const f = fixture(t);
  const dir = f.env.RUN_DIR;
  const rootfs = path.join(dir, 'rootfs');
  const dsh = path.join(rootfs, 'root/.dsh');
  fs.mkdirSync(dsh, { recursive: true });
  const runLog = path.join(f.env.RUN_DIR, 'lan-proxy.log');
  const targetLog = path.join(dsh, 'lan-proxy.log');
  f.write('dsh.pid', '123'); f.write('native.pid', '123');
  const runHost = (extra = '') => spawnSync('bash', ['-c', `
    kill() { return 0; }
    pgrep() { return 1; }
    pkill() { return 0; }
    sleep() { :; }
    pm() { :; }
    is_running() { return 1; }
    get_lan_host() { printf 192.168.1.2; }
    chroot() { printf "已启动\n"; }
    IN_CONTAINER=0
    ROOTFS="${rootfs}"
    LAN_LOG="${runLog}"
    PROXY_JS="${f.env.CONFIG_JS}"
    ${body('do_start')}
    ${extra}
    do_start
  `], { env: f.env, encoding: 'utf8', timeout: 2000 });
  const ok = runHost();
  assert.equal(ok.status, 0, ok.stdout + ok.stderr);
  assert.ok(fs.lstatSync(runLog).isSymbolicLink());
  assert.equal(fs.realpathSync(runLog), fs.realpathSync(targetLog));
  assert.match(fs.readFileSync(targetLog, 'utf8'), /已启动/);

  const victim = path.join(dir, 'victim');
  fs.writeFileSync(victim, 'untouched');
  fs.unlinkSync(targetLog);
  fs.symlinkSync(victim, targetLog);
  const blocked = runHost();
  assert.equal(blocked.status, 1);
  assert.equal(fs.readFileSync(victim, 'utf8'), 'untouched');
});
