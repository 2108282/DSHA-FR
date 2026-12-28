// node --test tools/test-lan-proxy.cjs
// Only a fake DSH, VM-isolated files/process/bridge and OS-assigned loopback ports.
const test = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { EventEmitter, once } = require('node:events');
const http = require('node:http');
const net = require('node:net');
const vm = require('node:vm');

const relative = 'rootfs-overlay/root/.dsh/dsha-lan-proxy.js';
const source = readFileSync(join(__dirname, '..', relative), 'utf8');
const { selectLanAddress } = require('../rootfs-overlay/root/.dsh/dsha-lan-config.js');
const loopback = '127.0.0.1';
const externalHost = '192.0.2.10:3081';
const externalOrigin = 'http://' + externalHost;
const nativeToken = 'fixture-native-token-not-a-real-token';
const signedCookie = 'dsh-auth-fixture=browser.signed-native';
const nativeCookies = [signedCookie + '; Max-Age=3600; Path=/; HttpOnly; SameSite=Strict',
  'dsh-remote-fixture=remote.signed-native; Path=/; HttpOnly', 'theme=light; Path=/'];
const unauthorized = '<html>DSH native login and pairing</html>';

async function collectResponse(res) {
  let data = '';
  for await (const chunk of res) data += chunk;
  return { status: res.statusCode, statusMessage: res.statusMessage,
    headers: res.headers, cookies: res.headers['set-cookie'] || [], data };
}

async function fixture(t, config = {}) {
  const state = { requests: [], upgrades: [], outbound: [], logins: 0, logs: [],
    files: new Map(), reads: [], signals: [], bridgeRequests: [], timers: new Set(),
    watcher: null, listenCalls: [], headerTimeout: 15000,
    externalHost: config.dynamic ? '192.168.1.20:3081' : externalHost,
    localAddress: '192.168.1.20',
    interfaces: { wlan0: [{ address: '192.168.1.20', family: 'IPv4', internal: false }] } };
  const allSockets = new Set();
  const proxySockets = new Set();
  const track = (server, owned) => server.on('connection', socket => {
    allSockets.add(socket);
    owned?.add(socket);
    socket.once('close', () => { allSockets.delete(socket); owned?.delete(socket); });
  });
  const trusted = headers => headers.host === state.externalHost &&
    (!headers.origin || headers.origin === 'http://' + state.externalHost);
  const upstream = track(http.createServer(async (req, res) => {
    const record = { method: req.method, url: req.url, headers: req.headers, body: '' };
    state.requests.push(record);
    req.on('error', () => {});
    if (state.handler?.(req, res, record)) return;
    try { for await (const data of req) record.body += data; }
    catch { return; }
    if (!trusted(req.headers)) {
      res.writeHead(403, { 'content-type': 'text/plain', 'x-native-reason': 'untrusted' });
      return res.end('native host/origin rejected');
    }
    if (state.rejected) {
      res.writeHead(state.rejected, { 'content-type': 'text/plain', 'www-authenticate': 'DSH',
        'set-cookie': ['dsh-auth-fixture=; Path=/; Max-Age=0'] });
      return res.end('native rejected ' + state.rejected);
    }
    const url = new URL(req.url, externalOrigin);
    if (req.method === 'GET' && url.pathname === '/' && url.searchParams.get('token') === nativeToken) {
      state.logins++;
      res.writeHead(303, { location: './', 'set-cookie': nativeCookies, 'cache-control': 'no-store' });
      return res.end('native token login');
    }
    if (req.method === 'POST' && req.url === '/?login=qr') {
      assert.equal(record.body, 'token=' + encodeURIComponent(nativeToken));
      state.logins++;
      res.writeHead(303, { location: './', 'set-cookie': nativeCookies });
      return res.end('native QR login');
    }
    if (req.method === 'POST' && /^\/pairing\/(request|status|cancel)$/.test(url.pathname)) {
      res.writeHead(200, { 'content-type': 'application/json' });
      return res.end(JSON.stringify({ native: true, path: req.url, body: record.body }));
    }
    if (!(req.headers.cookie || '').split(';').map(value => value.trim()).includes(signedCookie)) {
      res.writeHead(401, { 'content-type': 'text/html; charset=utf-8', 'www-authenticate': 'DSH' });
      return res.end(unauthorized);
    }
    res.writeHead(200, { 'set-cookie': nativeCookies, connection: 'keep-alive, x-native-hop',
      'x-native-hop': 'must-not-forward', 'keep-alive': 'timeout=37' });
    res.end('native signed browser');
  }));
  upstream.on('upgrade', (req, socket, head) => {
    state.upgrades.push({ method: req.method, url: req.url, headers: req.headers, head });
    socket.on('error', () => socket.destroy());
    if (state.upgradeHandler?.(req, socket, head)) return;
    const status = !trusted(req.headers) ? 403 : state.rejected ||
      ((req.headers.cookie || '').split(';').map(value => value.trim()).includes(signedCookie) ? 101 : 401);
    if (status !== 101) {
      const body = 'native WS rejected ' + status;
      return socket.end(`HTTP/1.1 ${status} ${http.STATUS_CODES[status]}\r\nContent-Length: ${Buffer.byteLength(body)}\r\nWWW-Authenticate: DSH\r\nSet-Cookie: dsh-auth-fixture=; Path=/; Max-Age=0\r\nConnection: close\r\n\r\n${body}`);
    }
    socket.write('HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Protocol: mux\r\nSet-Cookie: ' + nativeCookies[0] + '\r\n\r\n');
    if (head.length) socket.write(head);
    socket.pipe(socket);
  });
  upstream.listen(0, loopback);
  await once(upstream, 'listening');
  let proxy;
  const address = { hostname: loopback, port: 0 };
  t.after(async () => {
    for (const timer of state.timers) clearTimeout(timer);
    for (const socket of allSockets) socket.destroy();
    await Promise.all([proxy, upstream].filter(Boolean).map(server =>
      new Promise(resolve => server.close(resolve))));
  });

  state.startProxy = async () => {
    const proc = new EventEmitter();
    proc.env = { DSH_PORT: String(upstream.address().port),
      LAN_PORT: config.dynamic ? '3081' : '0', LAN_HOST: config.dynamic ? '0.0.0.0' : loopback,
      LAN_DYNAMIC: config.dynamic ? '1' : '0' };
    proc.kill = (pid, signal) => {
      state.signals.push({ pid, signal });
      const path = `/proc/${pid}/stat`;
      if (state.files.has(path)) state.files.set(path, state.files.get(path).replace(' T ', ' S '));
    };
    state.proc = proc;
    const fakeFs = {
      existsSync: path => state.files.has(path),
      readFileSync(path) {
        state.reads.push(path);
        if (!state.files.has(path)) throw Object.assign(new Error('fixture file missing'), { code: 'ENOENT' });
        return state.files.get(path);
      },
      readdirSync(path) { assert.equal(path, '/proc'); return ['600', '601']; },
      unlinkSync(path) { state.files.delete(path); },
      writeFileSync(path, value) { state.files.set(path, value); },
      renameSync(from, to) { state.files.set(to, state.files.get(from)); state.files.delete(from); },
      appendFileSync(path, value) { state.logs.push(value); }
    };
    const sandbox = { process: proc, Buffer, URL, encodeURIComponent,
      console: { log: (...args) => state.logs.push(args.join(' ')) },
      setTimeout(fn, ms) {
        if (fn.name === 'checkBacklogLoop') { state.watcher = fn; return undefined; }
        const timer = setTimeout(fn, ms === 15000 ? state.headerTimeout : ms);
        state.timers.add(timer);
        return timer;
      },
      clearTimeout(timer) { clearTimeout(timer); state.timers.delete(timer); },
      require(name) {
        if (name === 'fs') return fakeFs;
        if (name === 'net') return net;
        if (name === 'os') return { networkInterfaces: () => state.interfaces };
        if (name === './dsha-lan-config.js') return { selectLanAddress };
        assert.equal(name, 'http');
        return { ...http,
          createServer(handler) {
            proxy = track(http.createServer(handler), proxySockets);
            if (config.dynamic) proxy.on('connection', socket => {
              // The real listener stays loopback-only; simulate the accepted LAN interface in memory.
              Object.defineProperty(socket, 'localAddress', { configurable: true, get: () => state.localAddress });
            });
            const listen = proxy.listen;
            proxy.listen = function(port, host, ready) {
              state.listenCalls.push({ port, host });
              assert.equal(port, config.dynamic ? 3081 : 0);
              assert.equal(host, config.dynamic ? '0.0.0.0' : loopback);
              return listen.call(this, 0, loopback, ready);
            };
            return proxy;
          },
          request(options, callback) {
            assert.equal(options.hostname, loopback);
            assert.equal(options.port, upstream.address().port);
            state.outbound.push(options);
            return http.request(options, callback);
          },
          get(url, callback) {
            const parsed = new URL(url);
            assert.equal(parsed.origin, 'http://127.0.0.1:3095');
            assert.equal(parsed.pathname, '/app/freeze/state');
            state.bridgeRequests.push(url);
            callback({ resume() {} });
            return new EventEmitter();
          }
        };
      }
    };
    vm.runInNewContext(source, sandbox, { filename: 'dsha-lan-proxy.js' });
    await once(proxy, 'listening');
    address.port = proxy.address().port;
  };
  state.restart = async () => {
    for (const socket of proxySockets) socket.destroy();
    await new Promise(resolve => proxy.close(resolve));
    await state.startProxy();
  };
  state.options = (path, opts = {}) => ({ ...address, path,
    method: opts.method || (opts.body === undefined ? 'GET' : 'POST'),
    headers: { host: state.externalHost, 'user-agent': 'Edge fixture',
      ...(opts.cookie ? { cookie: opts.cookie } : {}), ...opts.headers } });
  state.open = (path, opts = {}) => http.request(state.options(path, opts));
  state.request = (path, opts = {}) => new Promise((resolve, reject) => {
    const request = http.request(state.options(path, opts), res => collectResponse(res).then(resolve, reject));
    request.on('error', reject);
    request.end(opts.body);
  });
  state.upgrade = (opts = {}) => new Promise((resolve, reject) => {
    const request = http.request(state.options(opts.path || '/api/remote.mux', {
      ...opts, headers: { connection: 'Upgrade', upgrade: 'websocket',
        'sec-websocket-protocol': 'mux', ...opts.headers }
    }));
    request.on('upgrade', (res, socket, head) => {
      socket.on('error', () => socket.destroy());
      resolve({ status: res.statusCode, cookies: res.headers['set-cookie'] || [], headers: res.headers, socket, head });
    });
    request.on('response', res => collectResponse(res).then(resolve, reject));
    request.on('error', reject);
    request.end();
  });
  state.raw = request => new Promise((resolve, reject) => {
    const socket = net.createConnection(address.port, loopback);
    let data = '';
    socket.on('data', chunk => { data += chunk; });
    socket.on('error', reject);
    socket.on('end', () => resolve(data));
    socket.on('connect', () => socket.end(request));
  });
  await state.startProxy();
  return state;
}

const options = { timeout: 5000 };

test('Full and Lite carry identical proxy source', () => {
  assert.equal(readFileSync(join(__dirname, '..', 'lite-update', relative), 'utf8'), source);
});

test('no LAN token is needed to reach the unmodified native 401 login page', options, async t => {
  const f = await fixture(t);
  const result = await f.request('/');
  assert.equal(result.status, 401);
  assert.equal(result.data, unauthorized);
  assert.equal(result.headers['www-authenticate'], 'DSH');
  assert.deepEqual(result.cookies, []);
  assert.equal(f.requests.length, 1);
  assert.equal(f.logins, 0);
  assert.equal(f.outbound.length, 1);
  assert.ok(!f.reads.some(path => /token|credentials|launch/.test(path)));
  assert.deepEqual(f.listenCalls, [{ port: 0, host: loopback }]);
});

test('native root token/query and signed cookies survive refresh, parallel HTTP, WS and proxy restart', options, async t => {
  const f = await fixture(t);
  const path = '/?token=' + nativeToken + '&page=a%2Fb+%20&token=duplicate&dsha_t=untouched';
  const first = await f.request(path);
  assert.equal(first.status, 303);
  assert.equal(first.headers.location, './');
  assert.deepEqual(first.cookies, nativeCookies);
  assert.equal(f.requests[0].url, path);
  assert.equal(f.logins, 1);
  const browserCookie = first.cookies.map(value => value.split(';')[0]).join('; ') + '; custom=a%2Fb';
  const responses = await Promise.all(Array.from({ length: 12 }, () =>
    f.request('/api?raw=+%20%2f', { cookie: browserCookie, headers: { origin: externalOrigin } })));
  assert.ok(responses.every(res => res.status === 200));
  assert.ok(responses.every(res => res.cookies.join('\n') === nativeCookies.join('\n')));
  // Node may create its own downstream keep-alive header; the upstream hop value must not leak.
  assert.ok(responses.every(res => res.headers['x-native-hop'] === undefined && res.headers['keep-alive'] !== 'timeout=37'));
  assert.ok(f.requests.slice(1).every(req => req.headers.cookie === browserCookie &&
    req.headers.host === externalHost && req.headers.origin === externalOrigin));
  const ws = await f.upgrade({ cookie: browserCookie, headers: { origin: externalOrigin } });
  assert.equal(ws.status, 101);
  assert.equal(ws.headers['sec-websocket-protocol'], 'mux');
  assert.deepEqual(ws.cookies, [nativeCookies[0]]);
  ws.socket.write('terminal/mux payload');
  assert.equal(String((await once(ws.socket, 'data'))[0]), 'terminal/mux payload');
  ws.socket.destroy();
  assert.equal(f.upgrades.at(-1).headers.cookie, browserCookie);
  assert.equal(f.upgrades.at(-1).headers.host, externalHost);
  assert.equal(f.upgrades.at(-1).headers.origin, externalOrigin);
  f.proc.emit('SIGUSR1');
  await f.restart();
  assert.equal((await f.request('/', { cookie: browserCookie })).status, 200);
  const reopened = await f.upgrade({ cookie: browserCookie });
  assert.equal(reopened.status, 101);
  reopened.socket.destroy();
  assert.equal(f.logins, 1);
  assert.equal(f.requests.at(-1).headers.cookie, browserCookie);
  assert.ok(!f.outbound.some(req => req.headers['x-dsha-token']));
  assert.ok(!f.logs.join(' ').includes(nativeToken));
});

test('anonymous native pairing request/status/cancel and fragment-driven QR form POST pass unchanged', options, async t => {
  const f = await fixture(t);
  for (const action of ['request', 'status', 'cancel']) {
    const path = '/pairing/' + action + '?raw=%2f+%20';
    const body = JSON.stringify({ id: 'pair-fixture', action });
    const result = await f.request(path, { body, headers: { origin: externalOrigin, 'content-type': 'application/json' } });
    assert.equal(result.status, 200);
    assert.deepEqual(JSON.parse(result.data), { native: true, path, body });
  }
  // Browsers never send URL fragments. Native login JS extracts the QR fragment and submits this form body.
  const browserUrl = new URL(externalOrigin + '/?login=qr#token=' + encodeURIComponent(nativeToken));
  const qrBody = browserUrl.hash.slice(1);
  const result = await f.request(browserUrl.pathname + browserUrl.search, {
    body: qrBody, headers: { origin: externalOrigin, 'content-type': 'application/x-www-form-urlencoded' }
  });
  assert.equal(result.status, 303);
  assert.deepEqual(result.cookies, nativeCookies);
  assert.equal(f.requests.at(-1).body, qrBody);
  assert.equal(f.requests.at(-1).url, '/?login=qr');
  assert.equal(f.requests.length, 4);
  assert.equal(f.logins, 1);
});

test('native Host/Origin rejection is not rewritten and spoofed forwarding headers never grant trust', options, async t => {
  const f = await fixture(t);
  const result = await f.request('/api', { cookie: signedCookie, headers: {
    host: 'attacker.example:3081', origin: 'http://attacker.example:3081',
    'x-forwarded-host': externalHost, 'x-forwarded-proto': 'http',
    'x-forwarded-for': '127.0.0.1', forwarded: `host=${externalHost};for=127.0.0.1`,
    connection: 'keep-alive, x-client-hop', 'x-client-hop': 'must-not-forward'
  } });
  assert.equal(result.status, 403);
  assert.equal(result.data, 'native host/origin rejected');
  const headers = f.requests.at(-1).headers;
  assert.equal(headers.host, 'attacker.example:3081');
  assert.equal(headers.origin, 'http://attacker.example:3081');
  assert.equal(headers.cookie, signedCookie);
  for (const name of ['x-forwarded-host', 'x-forwarded-for', 'x-forwarded-proto', 'forwarded', 'x-client-hop'])
    assert.equal(headers[name], undefined);
  assert.equal(f.logins, 0);
  assert.equal(f.outbound.length, 1);
});

test('invalid/missing/duplicate Host and identity-nominating Connection fail without reaching DSH', options, async t => {
  const f = await fixture(t);
  for (const host of ['user@192.0.2.10:3081', '192.0.2.10:65536', '[not-ipv6]:3081', '-bad.example', 'a'.repeat(261)]) {
    assert.equal((await f.request('/', { headers: { host } })).status, 400);
  }
  assert.equal((await f.request('/', { headers: { connection: 'host' } })).status, 400);
  assert.equal((await f.upgrade({ headers: { connection: 'Upgrade, Origin' } })).status, 400);
  assert.equal((await f.request('/', { headers: {
    connection: 'Sec-Fetch-Site', 'sec-fetch-site': 'cross-site'
  } })).status, 400);
  assert.equal((await f.upgrade({ headers: {
    connection: 'Upgrade, Sec-Fetch-Site', 'sec-fetch-site': 'cross-site'
  } })).status, 400);
  assert.match(await f.raw('GET / HTTP/1.0\r\nConnection: close\r\n\r\n'), /^HTTP\/1\.1 400 /);
  assert.match(await f.raw('GET / HTTP/1.1\r\nHost: ' + externalHost + '\r\nHost: attacker.example\r\nConnection: close\r\n\r\n'), /^HTTP\/1\.1 400 /);
  assert.equal(f.outbound.length, 0);
});

test('dynamic wildcard listener permits only current LAN Host and accepted local LAN interface', options, async t => {
  const f = await fixture(t, { dynamic: true });
  assert.deepEqual(f.listenCalls, [{ port: 3081, host: '0.0.0.0' }]);
  assert.equal((await f.request('/', { cookie: signedCookie })).status, 200);
  const ws = await f.upgrade({ cookie: signedCookie, headers: { origin: 'http://' + f.externalHost } });
  assert.equal(ws.status, 101);
  ws.socket.destroy();
  f.localAddress = '::ffff:192.168.1.20';
  assert.equal((await f.request('/', { cookie: signedCookie })).status, 200);
  f.localAddress = loopback;
  assert.equal((await f.request('/', { cookie: signedCookie })).status, 403);
  assert.equal((await f.upgrade({ cookie: signedCookie })).status, 403);
  f.localAddress = '10.23.45.67'; // A cellular/VPN destination never qualifies as this LAN interface.
  assert.equal((await f.request('/', { cookie: signedCookie })).status, 403);
  f.localAddress = '192.168.1.20';
  assert.equal((await f.request('/', { cookie: signedCookie, headers: {
    host: '127.0.0.1:3080', 'x-forwarded-host': f.externalHost
  } })).status, 403);
  // The interface guard does not repair a bad Origin or replace native authentication.
  const native = await f.request('/', { cookie: signedCookie, headers: { origin: 'http://attacker.example' } });
  assert.equal(native.status, 403);
  assert.equal(native.data, 'native host/origin rejected');
  assert.equal(f.requests.at(-1).headers.origin, 'http://attacker.example');
  assert.equal(f.outbound.length, 4);
  assert.equal(f.logins, 0);
});

test('dynamic LAN address changes work without restart and old IP/no-LAN requests fail closed', options, async t => {
  const f = await fixture(t, { dynamic: true });
  const first = await f.request('/?token=' + nativeToken);
  assert.equal(first.status, 303);
  assert.deepEqual(first.cookies, nativeCookies);
  const oldHost = f.externalHost;
  f.interfaces = { wlan0: [{ address: '192.168.2.30', family: 'IPv4', internal: false }] };
  f.externalHost = '192.168.2.30:3081';
  f.localAddress = '192.168.2.30';
  assert.equal((await f.request('/', { cookie: signedCookie, headers: { host: oldHost } })).status, 403);
  assert.equal((await f.upgrade({ cookie: signedCookie, headers: { host: oldHost } })).status, 403);
  f.localAddress = '192.168.1.20';
  assert.equal((await f.request('/', { cookie: signedCookie })).status, 403);
  f.localAddress = '192.168.2.30';
  assert.equal((await f.request('/', { cookie: signedCookie, headers: { origin: 'http://' + f.externalHost } })).status, 200);
  const ws = await f.upgrade({ cookie: signedCookie });
  assert.equal(ws.status, 101);
  ws.socket.destroy();
  assert.equal(f.upgrades.at(-1).headers.cookie, signedCookie);
  f.interfaces = { rmnet_data0: [{ address: '10.23.45.67', family: 'IPv4', internal: false }] };
  assert.equal((await f.request('/', { cookie: signedCookie })).status, 403);
  assert.equal((await f.upgrade({ cookie: signedCookie })).status, 403);
  assert.equal(f.listenCalls.length, 1);
  assert.equal(f.logins, 1);
  assert.equal(f.outbound.length, 3);
});

test('native 401 and 403 API POST/WS failures preserve status, cookies and body without login or replay', options, async t => {
  const f = await fixture(t);
  for (const status of [401, 403]) {
    f.rejected = status;
    const result = await f.request('/api', { cookie: signedCookie, body: 'submit-' + status });
    assert.equal(result.status, status);
    assert.equal(result.data, 'native rejected ' + status);
    assert.deepEqual(result.cookies, ['dsh-auth-fixture=; Path=/; Max-Age=0']);
    assert.equal(result.headers['www-authenticate'], 'DSH');
    const ws = await f.upgrade({ cookie: signedCookie, path: '/api/remote.mux?raw=%2f+%20' });
    assert.equal(ws.status, status);
    assert.equal(ws.data, 'native WS rejected ' + status);
    assert.deepEqual(ws.cookies, ['dsh-auth-fixture=; Path=/; Max-Age=0']);
    assert.equal(ws.headers['www-authenticate'], 'DSH');
  }
  assert.equal(f.logins, 0);
  assert.equal(f.requests.length, 2);
  assert.equal(f.upgrades.length, 2);
  assert.equal(f.outbound.length, 4);
  assert.ok(f.upgrades.every(req => req.headers.cookie === signedCookie));
});

test('chunked non-101 WS failure keeps native response body instead of synthetic rejection', options, async t => {
  const f = await fixture(t);
  f.upgradeHandler = (req, socket) => {
    socket.end('HTTP/1.1 429 Too Many Requests\r\nTransfer-Encoding: chunked\r\nRetry-After: 9\r\nConnection: close\r\n\r\n4\r\nslow\r\n0\r\n\r\n');
    return true;
  };
  const result = await f.upgrade({ cookie: signedCookie });
  assert.equal(result.status, 429);
  assert.equal(result.data, 'slow');
  assert.equal(result.headers['retry-after'], '9');
  assert.equal(result.headers['transfer-encoding'], undefined);
  assert.equal(f.upgrades.length, 1);
});

test('anonymous and untrusted WS use native rejection, with no forwarding-header trust shortcut', options, async t => {
  const f = await fixture(t);
  const anonymous = await f.upgrade();
  assert.equal(anonymous.status, 401);
  assert.equal(anonymous.data, 'native WS rejected 401');
  const untrusted = await f.upgrade({ cookie: signedCookie, headers: {
    origin: 'http://attacker.example', 'x-forwarded-host': externalHost,
    forwarded: `host=${externalHost}`
  } });
  assert.equal(untrusted.status, 403);
  assert.equal(untrusted.data, 'native WS rejected 403');
  assert.equal(f.upgrades.at(-1).headers.origin, 'http://attacker.example');
  assert.equal(f.upgrades.at(-1).headers['x-forwarded-host'], undefined);
  assert.equal(f.upgrades.at(-1).headers.forwarded, undefined);
  assert.equal(f.outbound.length, 2);
  assert.equal(f.logins, 0);
});

test('WS preserves both handshake-head directions and closes an aborted pending handshake', options, async t => {
  const f = await fixture(t);
  f.upgradeHandler = (req, socket, head) => {
    socket.write('HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\nupstream-head');
    if (head.length) socket.write(head);
    socket.pipe(socket);
    return true;
  };
  const client = net.createConnection(f.options('/').port, loopback);
  client.on('error', () => {});
  t.after(() => client.destroy());
  const received = Promise.withResolvers();
  let data = '';
  client.on('data', chunk => {
    data += chunk;
    if (data.includes('upstream-headclient-head')) received.resolve();
  });
  await once(client, 'connect');
  client.write(`GET /api/remote.mux HTTP/1.1\r\nHost: ${externalHost}\r\nCookie: ${signedCookie}\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\nclient-head`);
  await received.promise;
  assert.match(data, /^HTTP\/1\.1 101 Switching Protocols/);
  client.destroy();
  const reached = Promise.withResolvers();
  // The fake peer must read FIN too; a paused fixture would hide even a correctly closed proxy socket.
  f.upgradeHandler = (req, socket) => {
    // HTTP upgraded sockets are half-open: a real WS peer also ends its writable side on FIN.
    socket.once('end', () => socket.end());
    socket.resume();
    reached.resolve(socket);
    return true;
  };
  const request = f.open('/api/remote.mux', { cookie: signedCookie,
    headers: { connection: 'Upgrade', upgrade: 'websocket' } });
  request.on('error', () => {});
  request.end();
  const socket = await reached.promise;
  const closed = once(socket, 'close');
  request.destroy();
  await closed;
  assert.equal(f.upgrades.length, 2);
  assert.equal(f.outbound.length, 2);
});

test('pending WS early-frame buffering is bounded without replaying the handshake', options, async t => {
  const f = await fixture(t);
  f.upgradeHandler = (req, socket) => {
    socket.once('end', () => socket.end());
    socket.resume();
    return true;
  };
  const result = await f.raw(`GET /api/remote.mux HTTP/1.1\r\nHost: ${externalHost}\r\nCookie: ${signedCookie}\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n` + 'x'.repeat(70000));
  assert.match(result, /^HTTP\/1\.1 413 /);
  assert.ok(f.outbound.length <= 1);
  assert.equal(f.logins, 0);
});

test('SSE remains incremental and browser stream abort closes the upstream without replay', options, async t => {
  const f = await fixture(t);
  f.headerTimeout = 30;
  let upstreamResponse;
  const reached = Promise.withResolvers();
  f.handler = (req, res) => {
    upstreamResponse = res;
    res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-cache' });
    res.write('data: first\n\n');
    reached.resolve();
    return true;
  };
  const request = f.open('/events', { cookie: signedCookie });
  request.on('error', () => {});
  const responsePromise = once(request, 'response');
  request.end();
  await reached.promise;
  const [response] = await responsePromise;
  response.on('error', () => {});
  assert.equal(response.headers['content-type'], 'text/event-stream');
  const first = String((await once(response, 'data'))[0]);
  assert.equal(first, 'data: first\n\n');
  const second = once(response, 'data');
  // Longer than the isolated header timeout: an established stream must not have an idle deadline.
  await new Promise(resolve => setTimeout(resolve, 60));
  upstreamResponse.write('data: second\n\n');
  assert.equal(String((await second)[0]), 'data: second\n\n');
  const closed = once(upstreamResponse, 'close');
  response.destroy();
  request.destroy();
  await closed;
  assert.equal(f.requests.length, 1);
  assert.equal(f.outbound.length, 1);
});

test('aborted streaming upload closes its upstream and never resubmits the POST', options, async t => {
  const f = await fixture(t);
  f.headerTimeout = 30;
  const reached = Promise.withResolvers();
  const closed = Promise.withResolvers();
  f.handler = req => {
    req.on('data', () => reached.resolve());
    req.once('close', () => closed.resolve());
    return true;
  };
  const request = f.open('/upload', { method: 'POST', cookie: signedCookie });
  request.on('error', () => {});
  request.write('partial upload');
  await reached.promise;
  await new Promise(resolve => setTimeout(resolve, 60));
  assert.equal(request.destroyed, false);
  request.destroy();
  await closed.promise;
  assert.equal(f.requests.length, 1);
  assert.equal(f.requests[0].method, 'POST');
  assert.equal(f.outbound.length, 1);
});

test('upstream errors/header timeouts return 502 once, without reauthorizing or replaying POST', options, async t => {
  const f = await fixture(t);
  f.handler = (req, res) => { req.socket.destroy(); return true; };
  assert.equal((await f.request('/error', { cookie: signedCookie, body: 'once' })).status, 502);
  f.headerTimeout = 30;
  f.handler = req => { req.resume(); return true; };
  assert.equal((await f.request('/timeout', { cookie: signedCookie, body: 'once' })).status, 502);
  f.upgradeHandler = () => true;
  assert.equal((await f.upgrade({ cookie: signedCookie })).status, 502);
  assert.equal(f.requests.length, 2);
  assert.equal(f.upgrades.length, 1);
  assert.equal(f.outbound.length, 3);
  assert.equal(f.logins, 0);
});

test('proxy wakes only the intended backend, not a local TCP backlog, and signals recalibration', options, async t => {
  const f = await fixture(t);
  const bridgeToken = 'fixture-bridge-only/+&';
  f.files.set('/root/.dsh/dsh.pid', '600');
  f.files.set('/proc/600/stat', '600 (fixture node) T 1 ' + '0 '.repeat(17) + '1234 0');
  f.files.set('/proc/600/cmdline', 'node\0/usr/local/lib/node_modules/@deepseek-ai/dsh/lib/bin.js\0web\0');
  f.files.set('/proc/601/stat', '601 (fixture-child) T 600');
  f.files.set('/root/.dsh/freezer.state', 'frozen');
  f.files.set('/root/.dsh/.bridge_token', bridgeToken);
  assert.equal((await f.request('/', { cookie: signedCookie })).status, 200);
  assert.deepEqual(f.signals, [{ pid: 601, signal: 'SIGCONT' }, { pid: 600, signal: 'SIGCONT' }]);
  assert.equal(f.files.has('/root/.dsh/freezer.state'), false);
  assert.equal(f.bridgeRequests.length, 1);
  assert.equal(new URL(f.bridgeRequests[0]).searchParams.get('token'), bridgeToken);
  assert.equal(f.requests[0].headers['x-dsha-token'], undefined);
  f.files.set('/proc/600/stat', '600 (fixture) T 1');
  const port = f.outbound[0].port.toString(16).toUpperCase().padStart(4, '0');
  f.files.set('/proc/net/tcp', ` 0: 0100007F:${port} 00000000:0000 0A 00000000:00000001\n`);
  assert.equal(f.watcher, null);
  assert.equal(f.files.get('/root/.dsh/freezer-v1/resume'), '1 600 1234\n');
  assert.equal(f.bridgeRequests.length, 1);
  assert.equal(f.signals.filter(signal => signal.pid === 600).length, 1);
  assert.ok(!f.logs.join(' ').includes(bridgeToken));
  assert.equal(f.outbound.length, 1);
});

test('LAN wake respects recorded child identities and preserves a failed thaw for retry', options, async t => {
  const f = await fixture(t);
  const stat = (pid, parent, ticks) => `${pid} (fixture node) T ${parent} ` + '0 '.repeat(17) + `${ticks} 0`;
  f.files.set('/root/.dsh/dsh.pid', '600');
  f.files.set('/proc/600/stat', stat(600, 1, 1234));
  f.files.set('/proc/600/cmdline', 'node\0/usr/local/lib/node_modules/@deepseek-ai/dsh/lib/bin.js\0web\0');
  f.files.set('/proc/601/stat', stat(601, 600, 11)); // already paused by user
  f.files.set('/proc/602/stat', stat(602, 600, 22)); // recycled pid
  f.files.set('/proc/603/stat', stat(603, 600, 33));
  f.files.set('/root/.dsh/freezer.state', 'FROZEN');
  const list = '/root/.dsh/freezer-v1/children';
  f.files.set(list, '602 21\n603 33\n');
  const send = f.proc.kill;
  f.proc.kill = () => { throw new Error('mock CONT failure'); };
  await f.request('/', { cookie: signedCookie });
  assert.equal(f.files.has('/root/.dsh/freezer.state'), true);
  assert.equal(f.files.has('/root/.dsh/freezer-v1/resume'), false);
  f.proc.kill = send;
  await f.request('/', { cookie: signedCookie });
  assert.deepEqual(f.signals.map(s => s.pid), [603, 600]);
  assert.equal(f.files.get(list), '602 21\n603 33\n');
  assert.equal(f.files.has('/root/.dsh/freezer.state'), false);
});
