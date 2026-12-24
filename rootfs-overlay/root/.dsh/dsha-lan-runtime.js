'use strict';

// Host-only deployment glue. The official WebServer, Connection credential
// verifiers, Remote login pages and frontend-static remain their own providers.
const fs = require('node:fs');
const os = require('node:os');
const { createRequire } = require('node:module');
const nativeRequire = createRequire('/usr/local/lib/node_modules/@deepseek-ai/dsh/package.json');
const NativeWebApp = nativeRequire('@deepseek-ai/dsh-web-app');
const FrontendStatic = nativeRequire('@deepseek-ai/dsh-host-frontend-static');
const { Context } = nativeRequire('@deepseek-ai/cordis');
const { auditStartupEntries } = nativeRequire('@deepseek-ai/dsh-app-boot');
const { launchEnvironmentOf, launchedThroughSsh } = nativeRequire('@deepseek-ai/dsh-launch-environment');
const { selectLanAddress } = require('./dsha-lan-config.js');

const LAN_PORT = '3081';
const MARKER = '/root/.dsh/.lan_native_pid';
const ANNOUNCED_ROOTS = new WeakSet();

function header(headers, name) {
  if (headers instanceof Headers) return headers.get(name) ?? undefined;
  const value = headers[name];
  return typeof value === 'string' ? value : undefined;
}

function currentAddress() {
  // An unavailable interface snapshot must close LAN admission, never keep an
  // old address. No timer or persisted advertisement can become stale.
  try { return selectLanAddress(os.networkInterfaces()); } catch { return ''; }
}

function isLanAuthority(host) {
  if (typeof host !== 'string') return false;
  try { return new URL(`http://${host}`).port === LAN_PORT; } catch {
    return /:0*3081(?:[\s/\\?#]|$)/.test(host);
  }
}

function trustedLanRequest(request, address) {
  const host = header(request.headers, 'host');
  if (!address || host !== `${address}:${LAN_PORT}`) return false;
  const site = header(request.headers, 'sec-fetch-site');
  // The native fence rejects cross-site. Also fail closed for malformed or
  // duplicated metadata rather than silently dropping a browser's marker.
  if (request.headers instanceof Headers ? request.headers.has('sec-fetch-site')
    : request.headers['sec-fetch-site'] !== undefined) {
    if (!['same-origin', 'same-site', 'none'].includes(site)) return false;
  }
  const origin = header(request.headers, 'origin');
  const hasOrigin = request.headers instanceof Headers ? request.headers.has('origin')
    : request.headers.origin !== undefined;
  if (!hasOrigin) return true;
  if (origin === undefined) return false;
  try {
    const parsed = new URL(origin);
    return ['http:', 'https:'].includes(parsed.protocol) && parsed.host === host
      && parsed.origin === origin;
  } catch { return false; }
}

function advertisedUrl(webServer) {
  const address = currentAddress();
  return address ? `http://${address}:${LAN_PORT}/` : webServer.getOrigin();
}

function authorizeLan(ctx, request, policy) {
  if (!isLanAuthority(header(request.headers, 'host'))) return undefined;
  if (!trustedLanRequest(request, currentAddress())) return { kind: 'deny', status: 403 };
  if (policy === 'deny') return { kind: 'deny', status: 403 };
  if (policy === 'anonymous') return { kind: 'allow' };
  // Source admission is not identity: only native Token/Remote Cookie verifiers
  // may produce the network Peer. Never use Connection.browserPeer/createPeer.
  const admission = ctx.connection.authentication.authenticate({ ...request, url: request.url.href });
  return 'rejection' in admission
    ? { kind: 'deny', status: admission.rejection }
    : { kind: 'allow', peer: admission.peer };
}

function writeMarker() {
  // O_NOFOLLOW refuses a symlink marker. fchmod also fixes an existing marker's
  // mode; writeFile's mode option by itself would only protect a new file.
  const fd = fs.openSync(MARKER, fs.constants.O_WRONLY | fs.constants.O_CREAT
    | fs.constants.O_TRUNC | fs.constants.O_NOFOLLOW, 0o600);
  try {
    fs.fchmodSync(fd, 0o600);
    fs.writeFileSync(fd, `${process.pid}\n`, 'utf8');
  } finally { fs.closeSync(fd); }
}

function removeOwnMarker() {
  try {
    if (fs.readFileSync(MARKER, 'utf8').trim() === String(process.pid)) fs.unlinkSync(MARKER);
  } catch (error) {
    if (error.code !== 'ENOENT') throw error;
  }
}

// Startup publication is the small browser-surface glue from the MIT-licensed
// @deepseek-ai/dsh-web-app (0.3.0-rc.1), with its maintained helpers reused.
// No core module on disk or authentication provider is patched; only
// connection.isTrustedRequest is wrapped at runtime for direct admit() callers.
function publishStartup(ctx, config, appRootUrl) {
  const handoffBrowser = config.openBrowser && !launchedThroughSsh(launchEnvironmentOf(ctx));
  if (!config.printUrl && !handoffBrowser) return;
  const lifetime = new AbortController();
  let opening;
  ctx.effect(() => async () => { lifetime.abort(); await opening; }, 'dsha-lan: startup handoff');
  const announceReady = () => {
    const root = ctx[Context.root];
    if (lifetime.signal.aborted || ctx.get('webServer') === undefined || ANNOUNCED_ROOTS.has(root)) return;
    const entries = [];
    ctx.emit(ctx.webServer, 'webserver/entry-url', appRootUrl(), entries);
    ANNOUNCED_ROOTS.add(root);
    if (config.printUrl) for (const entry of entries) console.log(`${entry.label}: ${entry.url}`);
    const entry = entries.find(item => item.open);
    if (handoffBrowser && entry !== undefined) {
      console.log('dsh web: opening the default browser; pass --no-open to disable');
      opening = NativeWebApp.internals.openBrowser(entry.url, lifetime.signal).catch(error => {
        if (lifetime.signal.aborted) return;
        const reason = (error instanceof Error ? error.message : String(error)).replaceAll(entry.url, '[login URL]');
        console.error(`dsha-lan: could not open the default browser because ${reason}; use the dsh web URL printed at startup`);
      });
    }
  };
  const settled = ctx.get('loader')?.await();
  if (settled === undefined) announceReady();
  else void settled.then(async () => {
    if (lifetime.signal.aborted) return;
    await auditStartupEntries(ctx[Context.root], 'dsh web', () => {});
    announceReady();
  }).catch(() => {
    // Native Loader/startup audit owns diagnostics; failed startup stays unpublished.
  });
}

function installLanTrustAdapter(ctx) {
  // Plugins such as dsh-better-sidebar call connection.admit(req) directly on
  // anonymous routes, bypassing webserver/authorize. Wrapping isTrustedRequest
  // (looked up dynamically inside admit() on every call) works even when this
  // runtime activates after those plugins cached connection.admit, while
  // keeping authentication and non-LAN checks completely native.
  const connection = ctx.connection;
  if (!connection || typeof connection.isTrustedRequest !== 'function') {
    console.warn('dsha-lan: connection.isTrustedRequest is unavailable; direct connection.admit() callers keep native trust policy');
    return () => {};
  }
  const hadOwn = Object.prototype.hasOwnProperty.call(connection, 'isTrustedRequest');
  const ownDesc = hadOwn ? Object.getOwnPropertyDescriptor(connection, 'isTrustedRequest') : undefined;
  const original = connection.isTrustedRequest;
  const wrapped = function isTrustedRequest(request) {
    if (isLanAuthority(header(request.headers, 'host'))) {
      return trustedLanRequest(request, currentAddress());
    }
    return original.call(this, request);
  };
  try {
    connection.isTrustedRequest = wrapped;
  } catch (error) {
    console.warn(`dsha-lan: could not wrap connection.isTrustedRequest (${error instanceof Error ? error.message : String(error)}); direct connection.admit() callers keep native trust policy`);
    return () => {};
  }
  return () => {
    // Cordis service proxies re-bind method reads, so compare the raw descriptor.
    const current = Object.getOwnPropertyDescriptor(connection, 'isTrustedRequest');
    if (current?.value !== wrapped) return;
    if (hadOwn && ownDesc) Object.defineProperty(connection, 'isTrustedRequest', ownDesc);
    else if (!delete connection.isTrustedRequest) connection.isTrustedRequest = original;
  };
}

exports.name = 'dsha-lan-runtime';
exports.inject = ['webServer', 'connection', 'connection.authentication'];
exports.Config = NativeWebApp.Config;
exports.apply = function apply(ctx, config) {
  const appRootUrl = () => advertisedUrl(ctx.webServer);
  ctx.provide('webApp', { getAdvertisedUrl: appRootUrl });
  ctx.plugin(FrontendStatic, { distIndex: NativeWebApp.internals.resolveDistIndex() });
  ctx.effect(() => installLanTrustAdapter(ctx), 'dsha-lan: dynamic LAN trust for connection.admit');
  ctx.on('webserver/authorize', (request, policy) => authorizeLan(ctx, request, policy), { prepend: true });
  // Token's /?token= middleware precedes normal route authorization. Guard that
  // public extension too, without performing or bypassing its token exchange.
  ctx.on('webserver/request', async (request, response, next) => {
    if (isLanAuthority(header(request.headers, 'host')) && !trustedLanRequest(request, currentAddress())) {
      response.writeHead(403, { 'cache-control': 'no-store' });
      response.end('forbidden');
      return;
    }
    await next();
  }, { prepend: true });
  if (config.surfaceContext) ctx.inject(['shellEnv'], runtimeCtx => {
    runtimeCtx.shellEnv.register({
      name: 'web-runtime',
      variables: { DSH_WEB_URL: { description: 'Advertised URL of the DeepSeek Harness Web GUI serving this session.' } },
      resolve: () => ({ DSH_WEB_URL: appRootUrl() }),
    });
  });
  ctx.effect(() => { writeMarker(); return removeOwnMarker; }, 'dsha-lan: native activation marker');
  publishStartup(ctx, config, appRootUrl);
};

// Pure hooks for isolated contract tests; production never changes them.
exports.internals = { header, isLanAuthority, trustedLanRequest, authorizeLan, advertisedUrl };
