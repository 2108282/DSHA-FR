#!/usr/bin/env node
'use strict';

// No production plugin is activated. Its filesystem and OS reads are VM mocks;
// native Cordis/Connection/Remote contracts run in an isolated in-memory Context.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { EventEmitter } = require('node:events');
const { Readable } = require('node:stream');
const { createRequire } = require('node:module');

const ROOT = path.resolve(__dirname, '..');
const RUNTIME = path.join(ROOT, 'rootfs-overlay/root/.dsh/dsha-lan-runtime.js');
const PATCH = path.join(ROOT, 'rootfs-overlay/root/.dsh/dsha-lan.patch.yml');
const NATIVE_PACKAGE = '/usr/local/lib/node_modules/@deepseek-ai/dsh/package.json';
// CI's source-only runner has no DSH installation. Do not pretend its native
// credential/provider contracts ran; the dependency-free regressions still run.
if (!fs.existsSync(NATIVE_PACKAGE)) {
  require('node:test')('native LAN runtime ABI requires the installed DSH runtime',
    { skip: 'No native DSH installation in this source-only environment' }, () => {});
} else {
const nativeRequire = createRequire('/usr/local/lib/node_modules/@deepseek-ai/dsh/package.json');
const NativeWebApp = nativeRequire('@deepseek-ai/dsh-web-app');
const { Context } = nativeRequire('@deepseek-ai/cordis');
const NativeConnection = nativeRequire('@deepseek-ai/dsh-client-connection');
const NativeRemote = nativeRequire('@deepseek-ai/dsh-client-remote-connection').default;
const NativeToken = nativeRequire('@deepseek-ai/dsh-host-authentication-token');
const { composeEntries } = nativeRequire('@deepseek-ai/dsh-app-boot');
const helper = require('../rootfs-overlay/root/.dsh/dsha-lan-config.js');
const MARKER = '/root/.dsh/.lan_native_pid';
let checks = 0;

function check(name, operation) {
  const result = operation();
  if (result && typeof result.then === 'function') return result.then(() => { checks++; console.log(`ok ${checks} - ${name}`); });
  checks++;
  console.log(`ok ${checks} - ${name}`);
}

function row(address) { return { address, family: 'IPv4', internal: false }; }

function loadRuntime(options = {}) {
  let interfaces = { wlan0: [row('192.168.10.2')] };
  const marker = { value: options.marker, mode: 0o644, writes: 0, deletes: 0, open: 0 };
  const printed = [];
  const warned = [];
  const opened = [];
  const audits = [];
  const fileMock = {
    constants: fs.constants,
    openSync(file, flags, mode) {
      assert.equal(file, MARKER);
      assert.ok(flags & fs.constants.O_NOFOLLOW);
      assert.equal(mode, 0o600);
      if (options.failMarker) throw Object.assign(new Error('marker unavailable'), { code: 'EACCES' });
      marker.open++;
      return 42;
    },
    fchmodSync(fd, mode) { assert.equal(fd, 42); marker.mode = mode; },
    writeFileSync(fd, text) { assert.equal(fd, 42); marker.value = text; marker.writes++; },
    closeSync(fd) { assert.equal(fd, 42); marker.open--; },
    readFileSync(file) {
      assert.equal(file, MARKER);
      if (marker.value === undefined) throw Object.assign(new Error('absent'), { code: 'ENOENT' });
      return marker.value;
    },
    unlinkSync(file) { assert.equal(file, MARKER); marker.value = undefined; marker.deletes++; },
  };
  const modules = name => {
    if (name === '@deepseek-ai/dsh-web-app') return {
      ...NativeWebApp,
      internals: {
        resolveDistIndex: () => '/test/native-frontend/index.html',
        openBrowser: async (url, signal) => { opened.push({ url, signal }); if (options.openError) throw new Error(options.openError.replace('{url}', url)); },
      },
    };
    if (name === '@deepseek-ai/dsh-app-boot') return { auditStartupEntries: async (...args) => { audits.push(args); if (options.auditError) throw new Error('audit failed'); } };
    if (name === '@deepseek-ai/dsh-host-frontend-static' && !options.realFrontend) return { name: 'frontend-static', apply() {} };
    return nativeRequire(name);
  };
  const exports = {};
  const sandbox = {
    exports, module: { exports }, process: { pid: 987654 }, Headers, URL, AbortController,
    console: { log: text => printed.push(text), error: text => printed.push(text), warn: text => warned.push(text) },
    require(name) {
      if (name === 'node:fs') return fileMock;
      if (name === 'node:os') return { networkInterfaces: () => { if (interfaces instanceof Error) throw interfaces; return interfaces; } };
      if (name === 'node:module') return { createRequire: anchor => { assert.equal(anchor, '/usr/local/lib/node_modules/@deepseek-ai/dsh/package.json'); return modules; } };
      if (name === './dsha-lan-config.js') return helper;
      throw new Error(`unexpected VM module ${name}`);
    },
  };
  vm.runInNewContext(fs.readFileSync(RUNTIME, 'utf8'), sandbox, { filename: RUNTIME });
  return { plugin: exports, marker, printed, warned, opened, audits, interfaces(value) { interfaces = value; } };
}

function fakeContext() {
  const listeners = new Map();
  const cleanups = [];
  const plugins = [];
  const shell = [];
  const ctx = {
    webServer: { getOrigin: () => 'http://127.0.0.1:3080' },
    connection: { authentication: { authenticate: () => ({ rejection: 401 }) } },
    shellEnv: { register: entry => { shell.push(entry); return () => shell.pop(); } },
    plugins, shell, listeners,
    provide(name, value) { ctx[name] = value; cleanups.push(() => { delete ctx[name]; }); },
    plugin(plugin, config) { plugins.push({ plugin, config }); cleanups.push(() => { plugins.pop(); }); },
    get(name) { return ctx[name]; },
    inject(names, operation) { if (names.every(name => ctx[name] !== undefined)) operation(ctx); },
    on(name, fn, options) {
      const rows = listeners.get(name) || [];
      if (options?.prepend) rows.unshift(fn); else rows.push(fn);
      listeners.set(name, rows);
      cleanups.push(() => rows.splice(rows.indexOf(fn), 1));
    },
    emit(subject, name, ...args) { assert.equal(subject, ctx.webServer); for (const fn of listeners.get(name) || []) fn(...args); },
    effect(operation) { const cleanup = operation(); if (typeof cleanup === 'function') cleanups.push(cleanup); },
    async cleanup() { for (const fn of cleanups.reverse()) await fn(); },
  };
  ctx[Context.root] = ctx;
  return ctx;
}

function request(host, extras = {}) {
  return { headers: { host, ...extras }, method: 'GET', url: new URL('http://x/api/example'), transport: 'http' };
}

function response() {
  const res = new EventEmitter();
  res.destroyed = false;
  res.writeHead = (status, headers) => { res.status = status; res.headers = headers; res.headersSent = true; return res; };
  res.end = body => { res.body = body; res.writableEnded = true; res.emit('finish'); return res; };
  return res;
}

async function testMockContracts() {
  const loaded = loadRuntime();
  const runtime = loaded.plugin;
  await check('native Config identity and complete runtime dependency contract', () => {
    assert.equal(runtime.Config, NativeWebApp.Config);
    assert.deepEqual(Array.from(runtime.inject), ['webServer', 'connection', 'connection.authentication']);
    const config = runtime.Config({ openBrowser: false, printUrl: false, surfaceContext: true });
    assert.equal(config.publicUrl, undefined);
    assert.equal(config.surfaceContext, true);
  });
  const ctx = fakeContext();
  runtime.apply(ctx, { openBrowser: false, printUrl: false, surfaceContext: true });
  await check('frontend-static and dynamic DSH_WEB_URL reuse native contracts', () => {
    assert.equal(ctx.plugins[0].plugin.name, 'frontend-static');
    assert.equal(ctx.plugins[0].config.distIndex, '/test/native-frontend/index.html');
    assert.equal(ctx.webApp.getAdvertisedUrl(), 'http://192.168.10.2:3081/');
    assert.equal(ctx.shell[0].resolve().DSH_WEB_URL, ctx.webApp.getAdvertisedUrl());
    loaded.interfaces({ wlan0: [row('10.4.0.3')] });
    assert.equal(ctx.webApp.getAdvertisedUrl(), 'http://10.4.0.3:3081/');
    assert.equal(ctx.shell[0].resolve().DSH_WEB_URL, 'http://10.4.0.3:3081/');
    loaded.interfaces({ rmnet0: [row('10.8.1.2')] });
    assert.equal(ctx.webApp.getAdvertisedUrl(), 'http://127.0.0.1:3080');
    loaded.interfaces(new Error('interfaces unavailable'));
    assert.equal(ctx.webApp.getAdvertisedUrl(), 'http://127.0.0.1:3080');
    loaded.interfaces({ wlan0: [row('192.168.10.2')] });
  });
  const authorize = ctx.listeners.get('webserver/authorize')[0];
  await check('current LAN passes anonymous admission without an owner Peer', () => {
    const admission = authorize(request('192.168.10.2:3081'), 'anonymous');
    assert.equal(admission.kind, 'allow');
    assert.equal(admission.peer, undefined);
    ctx.connection.authentication.authenticate = () => { throw new Error('anonymous must not authenticate'); };
    assert.equal(authorize(request('192.168.10.2:3081'), 'anonymous').kind, 'allow');
  });
  await check('required authentication preserves native Peer and rejection statuses', () => {
    const peer = { id: 'native-cookie-peer', signal: new AbortController().signal, principal: { kind: 'owner' } };
    let facts;
    ctx.connection.authentication.authenticate = value => { facts = value; return { peer }; };
    const req = request('192.168.10.2:3081', { cookie: 'native-cookie' });
    req.signal = new AbortController().signal;
    req.socket = { destroyed: false };
    assert.equal(authorize(req, 'required').peer, peer);
    assert.equal(facts.headers, req.headers);
    assert.equal(facts.url, req.url.href);
    assert.equal(facts.signal, req.signal);
    assert.equal(facts.socket, req.socket);
    for (const status of [401, 403, 503]) {
      ctx.connection.authentication.authenticate = () => ({ rejection: status });
      assert.equal(authorize(req, 'required').status, status);
    }
    assert.equal(authorize(req, 'deny').status, 403);
  });
  await check('old IP, unknown Host and noncanonical authorities are denied', () => {
    for (const host of ['192.168.10.3:3081', 'attacker.test:3081', '192.168.10.2:03081', '192.168.10.2:3081/', '192.168.10.2:3081 ', 'user@192.168.10.2:3081']) {
      assert.equal(authorize(request(host), 'anonymous').status, 403, host);
    }
    loaded.interfaces({ wlan0: [row('10.4.0.3')] });
    assert.equal(authorize(request('192.168.10.2:3081'), 'anonymous').status, 403);
    assert.equal(authorize(request('10.4.0.3:3081'), 'anonymous').kind, 'allow');
    loaded.interfaces({});
    assert.equal(authorize(request('10.4.0.3:3081'), 'anonymous').status, 403);
    loaded.interfaces({ wlan0: [row('192.168.10.2')] });
  });
  await check('Origin and Fetch Metadata enforce same-authority admission', () => {
    const host = '192.168.10.2:3081';
    for (const extras of [
      { origin: 'http://attacker.test' }, { origin: 'http://192.168.10.2:3080' }, { origin: 'null' },
      { origin: 'file://192.168.10.2:3081/' }, { origin: 'http://192.168.10.2:3081/path' },
      { origin: ['http://192.168.10.2:3081'] }, { 'sec-fetch-site': 'cross-site' },
      { 'sec-fetch-site': 'bogus' }, { 'sec-fetch-site': ['same-origin', 'cross-site'] },
      { 'sec-fetch-site': 'cross-site', origin: 'http://192.168.10.2:3081' },
    ]) assert.equal(authorize(request(host, extras), 'anonymous').status, 403);
    for (const origin of ['http://192.168.10.2:3081', 'https://192.168.10.2:3081']) {
      assert.equal(authorize(request(host, { origin, 'sec-fetch-site': 'same-origin' }), 'anonymous').kind, 'allow');
    }
    const req = request(host);
    req.headers = new Headers({ host, origin: `http://${host}`, 'sec-fetch-site': 'same-origin' });
    assert.equal(authorize(req, 'anonymous').kind, 'allow');
    assert.equal(authorize(request(host, { 'x-forwarded-host': 'attacker.test', 'x-forwarded-proto': 'https' }), 'anonymous').kind, 'allow');
    assert.equal(authorize(request('attacker.test:3081', { 'x-forwarded-host': host }), 'anonymous').status, 403);
  });
  await check('local 3080 stays delegated to native admission', () => {
    for (const host of ['127.0.0.1:3080', 'localhost:3080', '[::1]:3080']) {
      assert.equal(authorize(request(host, { origin: 'http://attacker.test' }), 'required'), undefined);
    }
  });
  await check('HTTP prepend fence covers native Token exchange middleware', async () => {
    const guard = ctx.listeners.get('webserver/request')[0];
    let delegated = 0;
    for (const req of [request('192.168.10.3:3081'), request('192.168.10.2:3081', { origin: 'http://attacker.test' })]) {
      req.url = '/?token=opaque-fixture';
      const res = response();
      await guard(req, res, async () => { delegated++; });
      assert.equal(res.status, 403);
      assert.equal(res.headers['cache-control'], 'no-store');
    }
    assert.equal(delegated, 0);
    await guard(request('127.0.0.1:3080'), response(), async () => { delegated++; });
    await guard(request('192.168.10.2:3081'), response(), async () => { delegated++; });
    assert.equal(delegated, 2);
  });
  await check('activation marker is private, closed and removed only by its PID', async () => {
    assert.equal(loaded.marker.value, '987654\n');
    assert.equal(loaded.marker.mode, 0o600);
    assert.equal(loaded.marker.open, 0);
    await ctx.cleanup();
    assert.equal(loaded.marker.value, undefined);
    assert.equal(loaded.marker.deletes, 1);
    assert.equal(ctx.webApp, undefined);
    assert.equal(ctx.listeners.get('webserver/authorize').length, 0);
    assert.equal(ctx.listeners.get('webserver/request').length, 0);
    const other = loadRuntime();
    const otherCtx = fakeContext();
    other.plugin.apply(otherCtx, { openBrowser: false, printUrl: false, surfaceContext: false });
    other.marker.value = '12345\n';
    await otherCtx.cleanup();
    assert.equal(other.marker.value, '12345\n');
    assert.equal(other.marker.deletes, 0);
    const failed = loadRuntime({ failMarker: true });
    assert.throws(() => failed.plugin.apply(fakeContext(), { openBrowser: false, printUrl: false, surfaceContext: false }), /marker unavailable/);
    assert.equal(failed.marker.writes, 0);
  });
}

async function testStartup() {
  await check('native entry-url and no-open/printUrl startup semantics survive', async () => {
    const loaded = loadRuntime();
    const ctx = fakeContext();
    ctx.on('webserver/entry-url', (root, entries) => entries.push({ label: 'dsh web', url: `${root}?token=fixture`, open: true }));
    loaded.plugin.apply(ctx, { openBrowser: false, printUrl: true, surfaceContext: false });
    assert.equal(loaded.printed[0], 'dsh web: http://192.168.10.2:3081/?token=fixture');
    assert.equal(loaded.opened.length, 0);
    assert.equal(ctx.shell.length, 0);
    await ctx.cleanup();
  });
  await check('native browser helper runs only after Loader audit and cancels on cleanup', async () => {
    const loaded = loadRuntime({ openError: 'failed {url}' });
    const ctx = fakeContext();
    let settle;
    ctx.loader = { await: () => new Promise(resolve => { settle = resolve; }) };
    ctx.on('webserver/entry-url', (root, entries) => entries.push({ label: 'entry', url: `${root}?token=fixture`, open: true }));
    loaded.plugin.apply(ctx, { openBrowser: true, printUrl: false, surfaceContext: false });
    assert.equal(loaded.opened.length, 0);
    settle();
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(loaded.audits.length, 1);
    assert.equal(loaded.opened.length, 1);
    assert.ok(loaded.printed.some(text => text.includes('[login URL]')));
    assert.ok(!loaded.printed.some(text => text.includes('?token=fixture')));
    await ctx.cleanup();
    assert.equal(loaded.opened[0].signal.aborted, true);
  });
  await check('failed audit and unload before Loader settlement stay unpublished', async () => {
    for (const disposed of [false, true]) {
      const loaded = loadRuntime({ auditError: !disposed });
      const ctx = fakeContext();
      let settle;
      ctx.loader = { await: () => new Promise(resolve => { settle = resolve; }) };
      loaded.plugin.apply(ctx, { openBrowser: true, printUrl: true, surfaceContext: false });
      if (disposed) await ctx.cleanup();
      settle();
      await new Promise(resolve => setImmediate(resolve));
      assert.equal(loaded.printed.length, 0);
      assert.equal(loaded.opened.length, 0);
      if (!disposed) await ctx.cleanup();
    }
  });
}

function memoryCredentials() {
  const records = new Map();
  return {
    async readRecord(key) { return records.get(key); },
    async modifyRecord(key, mutate) {
      const updated = await mutate(records.get(key));
      if (updated !== undefined) records.set(key, updated);
      return records.get(key);
    },
  };
}

async function testNativeContracts() {
  const ctx = new Context();
  const routes = new Map();
  let fallback;
  const webServer = {
    host: '127.0.0.1', port: 3080, protocol: 'http:',
    getOrigin: () => 'http://127.0.0.1:3080',
    register(route) { routes.set(route.path, route); return () => routes.delete(route.path); },
    registerFallback(value) { fallback = value; return () => { fallback = undefined; }; },
    readResource: async (_req, peer) => new Response(peer.principal.kind, { status: 200 }),
  };
  ctx.provide('webServer', webServer);
  ctx.provide('credentials', memoryCredentials());
  const loaded = loadRuntime({ realFrontend: true });
  // Simulate a plugin (e.g. dsh-better-sidebar) capturing connection.admit
  // BEFORE dsha-lan-runtime mounts.
  let cachedAdmit;
  let capturedBeforeWrap = false;
  const mkAdmitReq = (host, extras = {}) => ({
    ...request(host, extras),
    url: `http://${host}/sidebar/api/ping`,
    signal: new AbortController().signal,
    socket: { destroyed: false },
  });
  ctx.inject(['connection', 'connection.authentication'], providerCtx => {
    const conn = providerCtx.connection;
    capturedBeforeWrap = !Object.prototype.hasOwnProperty.call(conn, 'isTrustedRequest');
    const call = conn.admit;
    cachedAdmit = req => call.call(conn, req);
  });
  const connectionFork = ctx.plugin(NativeConnection);
  const tokenFork = ctx.plugin(NativeToken);
  const runtimeFork = ctx.plugin(loaded.plugin, { openBrowser: false, printUrl: false, surfaceContext: true });
  const remoteFork = ctx.plugin(NativeRemote, { pairing: { requestTtlMs: 10_000, pollIntervalMs: 1, retryMaxDelayMs: 10 } });
  try {
    // The root Fiber has no startup task. Await the providers themselves so
    // injected children can publish Connection/webApp before assertions run.
    await connectionFork.await();
    await tokenFork.await();
    await runtimeFork.await();
    await remoteFork.await();
    await check('real Cordis lifecycle mounts one webApp and native frontend fallback', () => {
      assert.equal(ctx.webApp.getAdvertisedUrl(), 'http://192.168.10.2:3081/');
      assert.ok(fallback?.resource);
      assert.ok(routes.get('/api'));
      assert.ok(routes.get('/pairing/request'));
      assert.equal(loaded.marker.value, '987654\n');
    });
    const authorize = (req, policy) => ctx.bail(webServer, 'webserver/authorize', req, policy);
    await check('native Connection accepts local 3080 and rejects unauthenticated current LAN', () => {
      assert.equal(authorize(request('127.0.0.1:3080'), 'anonymous').kind, 'allow');
      assert.equal(authorize(request('192.168.10.2:3081'), 'required').status, 401);
      assert.equal(authorize(request('attacker.test:3081'), 'anonymous').status, 403);
      const admission = authorize(request('192.168.10.2:3081'), 'anonymous');
      assert.equal(admission.kind, 'allow');
      assert.equal(admission.peer, undefined);
    });
    await check('native Remote login root returns 401 without credentials', async () => {
      const res = await routes.get('/').resource(new Request('http://192.168.10.2:3081/', { headers: { host: '192.168.10.2:3081' } }));
      assert.equal(res.status, 401);
      assert.match(await res.text(), /pairing/);
    });
    await check('native launch-token exchange stays native and is guarded before middleware', async () => {
      const entries = [];
      ctx.emit(webServer, 'webserver/entry-url', ctx.webApp.getAdvertisedUrl(), entries);
      const entry = entries.find(item => new URL(item.url).searchParams.has('token'));
      assert.ok(entry);
      const token = new URL(entry.url).searchParams.get('token');
      assert.match(token, /^[A-Za-z0-9_-]{43}$/);
      const exchange = async (host, origin) => {
        const req = Readable.from([]);
        Object.assign(req, {
          url: `/?token=${token}`, method: 'GET',
          headers: { host, origin, 'user-agent': 'isolated-native-token-test' },
          socket: { destroyed: false },
        });
        const res = response();
        await ctx.waterfall(webServer, 'webserver/request', req, res,
          async () => { throw new Error('native Token did not own exchange'); });
        return res;
      };
      assert.equal((await exchange('192.168.10.3:3081', 'http://192.168.10.3:3081')).status, 403);
      assert.equal((await exchange('192.168.10.2:3081', 'http://attacker.test')).status, 403);
      const res = await exchange('192.168.10.2:3081', 'http://192.168.10.2:3081');
      assert.equal(res.status, 303);
      assert.equal(res.headers.location, './');
      const tokenCookie = res.headers['set-cookie'].split(';', 1)[0];
      const admission = authorize(request('192.168.10.2:3081', {
        cookie: tokenCookie, 'user-agent': 'isolated-native-token-test',
      }), 'required');
      assert.equal(admission.kind, 'allow');
      assert.equal(admission.peer.principal.kind, 'owner');
      assert.notEqual(admission.peer.id, ctx.connection.browserPeer.id);
    });
    let cookie;
    await check('native one-use QR exchange mints a signature-verified Remote Cookie', async () => {
      // Private TS fields remain JS properties: fixture-only ticket allocation
      // avoids an owner RPC invocation and never reads production credentials.
      const ticket = ctx.remoteConnection.tickets.create('http://192.168.10.2:3081/', 120_000);
      const ticketUrl = new URL(ticket.url);
      const token = ticketUrl.hash.slice(1);
      assert.match(token, /^[A-Za-z0-9_-]{43}$/);
      const req = Readable.from([Buffer.from(token)]);
      Object.assign(req, {
        url: '/?login=qr', method: 'POST',
        headers: { host: '192.168.10.2:3081', origin: 'http://192.168.10.2:3081', 'content-type': 'text/plain', 'content-length': '43' },
        socket: { destroyed: false },
      });
      const res = response();
      await ctx.waterfall(webServer, 'webserver/request', req, res, async () => { throw new Error('QR request was not owned by native Remote'); });
      assert.equal(res.status, 204);
      cookie = res.headers['set-cookie'].split(';', 1)[0];
      assert.match(cookie, /^dsh-remote-/);
      const reqFacts = request('192.168.10.2:3081', { cookie });
      const admission = authorize(reqFacts, 'required');
      assert.equal(admission.kind, 'allow');
      assert.equal(admission.peer.principal.kind, 'owner');
      assert.notEqual(admission.peer.id, ctx.connection.browserPeer.id);
      // Avoid changing only unused padding bits of the final base64url digit.
      const tampered = cookie.slice(0, -3) + (cookie.at(-3) === 'a' ? 'b' : 'a') + cookie.slice(-2);
      const corrupt = request('192.168.10.2:3081', { cookie: tampered });
      assert.equal(authorize(corrupt, 'required').status, 401);
      const html = await routes.get('/').resource(new Request('http://192.168.10.2:3081/', { headers: reqFacts.headers }));
      assert.equal(html.status, 200);
    });
    await check('direct connection.admit() callers cached early follow dynamic LAN trust', () => {
      assert.equal(typeof cachedAdmit, 'function');
      assert.equal(capturedBeforeWrap, true);
      assert.equal(Object.prototype.hasOwnProperty.call(ctx.connection, 'isTrustedRequest'), true);
      assert.equal(cachedAdmit(mkAdmitReq('127.0.0.1:3080', {
        origin: 'http://127.0.0.1:3080', 'sec-fetch-site': 'same-origin',
      })).rejection, 401);
      assert.equal(cachedAdmit(mkAdmitReq('127.0.0.1:3080', {
        origin: 'http://attacker.test', 'sec-fetch-site': 'cross-site',
      })).rejection, 403);
      const ok = cachedAdmit(mkAdmitReq('192.168.10.2:3081', {
        origin: 'http://192.168.10.2:3081', 'sec-fetch-site': 'same-origin', cookie,
      }));
      assert.equal(ok.peer?.principal?.kind, 'owner');
      assert.equal(cachedAdmit(mkAdmitReq('192.168.10.2:3081', {
        origin: 'http://192.168.10.2:3081', 'sec-fetch-site': 'same-origin',
      })).rejection, 401);
      assert.equal(cachedAdmit(mkAdmitReq('192.168.10.2:3081', {
        origin: 'http://attacker.test', 'sec-fetch-site': 'cross-site', cookie,
      })).rejection, 403);
      assert.equal(cachedAdmit(mkAdmitReq('192.168.10.2:3081', {
        origin: 'null', cookie,
      })).rejection, 403);
      assert.equal(cachedAdmit(mkAdmitReq('attacker.test:3081', { cookie })).rejection, 403);
      assert.equal(cachedAdmit(mkAdmitReq('127.0.0.1:3081', { cookie })).rejection, 403);
    });
    await check('native Remote deployment and admission follow IP switch without restart', () => {
      assert.equal(ctx.remoteConnection.deployment().availability, 'available');
      loaded.interfaces({ wlan0: [row('10.4.0.3')] });
      assert.equal(ctx.remoteConnection.deployment().url, 'http://10.4.0.3:3081/');
      assert.equal(ctx.remoteConnection.deployment().availability, 'available');
      assert.equal(authorize(request('192.168.10.2:3081', { cookie }), 'required').status, 403);
      // Native Cookies are deliberately authority-bound; a new IP is a new login.
      assert.equal(authorize(request('10.4.0.3:3081', { cookie }), 'required').status, 401);
      assert.equal(cachedAdmit(mkAdmitReq('192.168.10.2:3081', { cookie })).rejection, 403);
      assert.equal(cachedAdmit(mkAdmitReq('10.4.0.3:3081', { cookie })).rejection, 401);
      loaded.interfaces({});
      assert.equal(ctx.remoteConnection.deployment().availability, 'unreachable-host');
      assert.equal(cachedAdmit(mkAdmitReq('10.4.0.3:3081', { cookie })).rejection, 403);
    });
    await check('real Cordis unload removes own marker, webApp and static fallback', async () => {
      await runtimeFork.dispose();
      assert.equal(loaded.marker.value, undefined);
      assert.equal(ctx.get('webApp'), undefined);
      assert.equal(fallback, undefined);
      assert.equal(Object.prototype.hasOwnProperty.call(ctx.connection, 'isTrustedRequest'), false);
      loaded.interfaces({ wlan0: [row('192.168.10.2')] });
      assert.equal(cachedAdmit(mkAdmitReq('192.168.10.2:3081', { cookie })).rejection, 403);
    });
  } finally { await ctx.fiber.dispose(); }
}

async function testPatch() {
  await check('native patch composition disables old runtime and inserts complete config', () => {
    const { load } = nativeRequire('js-yaml');
    const custom = nativeRequire('@deepseek-ai/cordis-plugin-loader').evaluate;
    assert.equal(typeof custom, 'function');
    // The loader's YAML schema preserves !!js markers; never evaluate user flags.
    const yaml = nativeRequire('js-yaml');
    const schema = yaml.DEFAULT_SCHEMA.extend(new yaml.Type('tag:yaml.org,2002:js', { kind: 'scalar', construct: value => ({ __jsExpr: value }) }));
    const patch = load(fs.readFileSync(PATCH, 'utf8'), { schema });
    const warnings = [];
    const base = [{ insert: [{ id: 'web-runtime', name: '@deepseek-ai/dsh-web-app', config: { printUrl: false } }] }];
    const entries = composeEntries([base, patch], text => warnings.push(text));
    assert.equal(warnings.length, 0);
    assert.equal(entries[0].disabled, true);
    assert.equal(entries[1].id, 'dsha-lan-runtime');
    assert.equal(entries[1].name, '/root/.dsh/dsha-lan-runtime.js');
    assert.deepEqual(entries[1].inject, ['webStartup']);
    assert.deepEqual(Object.keys(entries[1].config).sort(), ['openBrowser', 'printUrl', 'publicUrl', 'surfaceContext']);
    assert.equal(entries[1].config.openBrowser.__jsExpr, 'ctx.webStartup.openBrowser');
  });
  await check('full and lite runtime/patch mirror byte-for-byte', () => {
    for (const name of ['dsha-lan-runtime.js', 'dsha-lan.patch.yml']) {
      assert.equal(fs.readFileSync(path.join(ROOT, 'rootfs-overlay/root/.dsh', name), 'utf8'),
        fs.readFileSync(path.join(ROOT, 'lite-update/rootfs-overlay/root/.dsh', name), 'utf8'));
    }
  });
}

(async () => {
  await testMockContracts();
  await testStartup();
  await testNativeContracts();
  await testPatch();
  console.log(`PASS: ${checks} isolated dynamic LAN runtime checks; production files/credentials untouched.`);
})().catch(error => { console.error(error); process.exitCode = 1; });
}
