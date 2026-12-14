// node --test tools/test-lan-proxy.cjs
// Use only in-memory settings, a fake DSH and OS-assigned loopback ports.
const test = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { EventEmitter, once } = require('node:events');
const http = require('node:http');
const vm = require('node:vm');

const relative = 'rootfs-overlay/root/.dsh/dsha-lan-proxy.js';
const source = readFileSync(join(__dirname, '..', relative), 'utf8');
const loopback = '127.0.0.1';
const lan = 'test-lan-only';
const launch = 'test-local-launch-only-not-a-real-token';

async function fixture(t) {
  const files = new Map([
    ['/root/.dsh/.lan_token', lan], ['/root/.dsh/.bridge_token', 'test-bridge'],
    ['/root/.dsh/.launch_token', launch]
  ]);
  const state = { logins: 0, requests: [], upgrades: [], files, logs: [] };
  const upstream = http.createServer(async (req, res) => {
    if (req.url === '/?token=' + launch) {
      const number = ++state.logins;
      if (state.onLogin) await state.onLogin();
      res.writeHead(303, { location: './', 'set-cookie': `dsh-auth-fixture=login${number}; Max-Age=3600; Path=/; HttpOnly; SameSite=Strict` });
      return res.end();
    }
    let body = '';
    for await (const data of req) body += data;
    state.requests.push({ headers: req.headers, url: req.url, body });
    res.writeHead(state.rejected ? 401 : 200, { 'set-cookie': ['dsh-auth-fixture=private; Path=/', 'theme=light; Path=/'] });
    res.end('ok');
  });
  upstream.on('upgrade', (req, socket) => {
    state.upgrades.push(req.headers.cookie);
    socket.on('error', () => socket.destroy());
    if (state.rejected) return socket.end('HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n');
    socket.write('HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n');
    socket.pipe(socket);
  });
  const sockets = new Set();
  const track = server => server.on('connection', socket => {
    sockets.add(socket);
    socket.once('close', () => sockets.delete(socket));
  });
  track(upstream).listen(0, loopback);
  await once(upstream, 'listening');
  let proxy;
  t.after(() => {
    for (const socket of sockets) socket.destroy();
    proxy?.close();
    upstream.close();
  });
  const proc = new EventEmitter();
  proc.env = { DSH_PORT: String(upstream.address().port), LAN_PORT: '0' };
  const sandbox = {
    process: proc, Buffer, URL, AbortController, AbortSignal,
    console: { log: (...args) => state.logs.push(args.join(' ')) },
    setTimeout(fn, ms) { if (fn.name !== 'checkBacklogLoop') return setTimeout(fn, ms); },
    require(name) {
      if (name === 'crypto') return require('node:crypto');
      if (name === 'fs') return {
        existsSync: path => files.has(path),
        readFileSync(path) {
          if (!files.has(path)) throw Object.assign(new Error('fixture file missing'), { code: 'ENOENT' });
          return files.get(path);
        }
      };
      assert.equal(name, 'http');
      return { ...http, createServer(handler) {
        proxy = track(http.createServer(handler));
        proxy.listen = (port, host, ready) => http.Server.prototype.listen.call(proxy, 0, loopback, ready);
        return proxy;
      } };
    }
  };
  vm.runInNewContext(source, sandbox, { filename: 'dsha-lan-proxy.js' });
  await once(proxy, 'listening');
  const address = { hostname: loopback, port: proxy.address().port };
  state.rotate = value => {
    files.set('/root/.dsh/.lan_token', value);
    proc.emit('SIGUSR1');
  };
  state.request = (path, cookie = '', extra = {}, body) => new Promise((resolve, reject) => {
    const headers = { cookie, 'user-agent': 'Edge fixture', ...extra };
    const request = http.request({ ...address, path, headers, method: body ? 'POST' : 'GET' }, async res => {
      let data = '';
      for await (const chunk of res) data += chunk;
      const cookies = res.headers['set-cookie'] || [];
      const session = cookies.find(line => /^dsha_lan_session=[\w-]+;/.test(line))?.split(';')[0];
      resolve({ status: res.statusCode, cookies, session, data, location: res.headers.location });
    });
    request.on('error', reject);
    request.end(body);
  });
  state.upgrade = cookie => new Promise((resolve, reject) => {
    const request = http.get({ ...address, path: '/api/remote.mux', headers: {
      connection: 'Upgrade', upgrade: 'websocket', cookie
    }});
    request.on('upgrade', (res, socket) => {
      socket.on('error', () => socket.destroy());
      resolve({ status: res.statusCode, socket });
    });
    request.on('response', res => { res.resume(); resolve({ status: res.statusCode }); });
    request.on('error', reject);
  });
  return state;
}

test('one Edge profile retains one login across refresh, parallel requests and mux reconnect', async t => {
  const f = await fixture(t);
  assert.equal(f.logins, 0);
  const first = await f.request('/?token=' + lan + '&page=2');
  assert.equal(first.status, 303);
  assert.equal(first.location, '/?page=2');
  assert.ok(first.session);
  assert.match(first.cookies.join(' '), /dsha_lan_session=[\w-]+; Path=\/; HttpOnly/);
  const ws = await f.upgrade(first.session);
  assert.equal(ws.status, 101);
  for (let i = 0; i < 20; i++) {
    f.files.set('/root/.dsh/.credentials.yaml', 'unrelated change ' + i);
    const res = await f.request('/', first.session);
    assert.equal(res.status, 200);
    assert.deepEqual(res.cookies, ['theme=light; Path=/']);
  }
  await Promise.all(Array.from({ length: 12 }, () => f.request('/api', first.session, {}, 'hello')));
  assert.equal(f.requests.filter(r => r.body === 'hello').length, 12);
  assert.ok(f.requests.every(r => r.headers.cookie === 'dsh-auth-fixture=login1'));
  ws.socket.write('still open');
  assert.equal(String((await once(ws.socket, 'data'))[0]), 'still open');
  ws.socket.destroy();
  assert.equal((await f.upgrade(first.session)).status, 101);
  assert.deepEqual(f.upgrades, ['dsh-auth-fixture=login1', 'dsh-auth-fixture=login1']);
  await f.request('/?token=' + lan, first.session);
  assert.equal(f.logins, 1);
  const second = await f.request('/', '', { 'x-token': lan });
  assert.ok(second.session && first.session !== second.session);
  assert.equal(f.requests.at(-1).headers.cookie, 'dsh-auth-fixture=login2');
  assert.equal(f.logins, 2);
});

test('rotation closes the old mux and requires the new LAN token', async t => {
  const f = await fixture(t);
  const { session } = await f.request('/?token=' + lan);
  const { socket } = await f.upgrade(session);
  const closed = once(socket, 'close');
  socket.resume();
  f.rotate('new-test-token');
  await closed;
  assert.equal((await f.request('/', session)).status, 401);
  assert.equal((await f.upgrade(session)).status, 401);
  assert.equal((await f.request('/?token=' + lan)).status, 401);
  const fresh = await f.request('/?token=new-test-token', session);
  assert.ok(fresh.session && fresh.session !== session);
  assert.equal((await f.request('/', fresh.session)).status, 200);
  assert.equal(f.logins, 2);
  assert.ok(!f.logs.join(' ').includes('new-test-token'));
});

test('in-flight login cannot survive rotation, empty LAN token fails closed', async t => {
  const f = await fixture(t);
  const start = Promise.withResolvers();
  const finish = Promise.withResolvers();
  f.onLogin = () => { start.resolve(); return finish.promise; };
  const pending = f.request('/?token=' + lan).catch(() => null);
  await start.promise;
  f.rotate('');
  finish.resolve();
  assert.equal((await pending)?.session, undefined);
  assert.equal((await f.request('/?token=test-bridge')).status, 401);
  assert.equal(f.requests.length, 0);
});

test('legacy home load migrates once, API rejection never replays requests', async t => {
  const f = await fixture(t);
  const old = 'dsha_lan_token=' + lan;
  assert.equal((await f.request('/api', old)).status, 401);
  const { session } = await f.request('/', old);
  assert.ok(session);
  f.rejected = true;
  assert.equal((await f.request('/api', session, {}, 'submit')).status, 401);
  assert.equal((await f.request('/', session)).status, 401);
  assert.equal(f.logins, 1);
  assert.equal(f.requests.filter(r => r.body === 'submit').length, 1);
});

test('rejected mux cannot reauthorize itself, missing startup data is recoverable', async t => {
  const f = await fixture(t);
  f.files.delete('/root/.dsh/.launch_token');
  assert.equal((await f.request('/?token=' + lan)).status, 502);
  f.files.set('/root/.dsh/.launch_token', launch);
  const { session } = await f.request('/?token=' + lan);
  f.rejected = true;
  assert.equal((await f.upgrade(session)).status, 401);
  assert.equal((await f.upgrade(session)).status, 401);
  assert.equal(f.logins, 1);
  assert.equal(f.upgrades.length, 1);
});
