#!/usr/bin/env node
/**
 * DSHA 局域网反向代理守护服务 (DSHA LAN Proxy Daemon - Universal Edition)
 * 监听 0.0.0.0:3081 -> 转发至 127.0.0.1:3080
 *
 * 核心设计原则（KernelSU / Magisk 通用，零侵入官方核心）：
 * 1. 【双向解耦与安全门禁】：外网仅识别 DSHA 局域网 Token (.lan_token / .bridge_token)，支持 URL/Header/Cookie 三重呈现；
 * 2. 每个浏览器独立使用 DSH 官方登录入口，后端 Cookie 只保存在代理内存中。
 * 3. 转发前清除局域网登录参数，重写 Host 与 Origin。
 * 4. DSH 返回 401 后结束该登录，不自动重新授权或重放请求。
 * 5. 【全双工流与 WebSocket 穿透】：完整支持 Terminal、Remote Mux (/api/remote.mux) 及 EventSource 长连接；
 * 6. 更换 Token 时通过 SIGUSR1 断开旧连接并清空所有代理登录。
 */

const http = require('http');
const fs = require('fs');
const crypto = require('crypto');

const LAN_PORT = parseInt(process.env.LAN_PORT || '3081', 10);
const BACKEND_PORT = parseInt(process.env.DSH_PORT || '3080', 10);
const BACKEND_HOST = '127.0.0.1';
const AUTHORITY = `${BACKEND_HOST}:${BACKEND_PORT}`;

const LAN_TOKEN_FILES = [
  '/root/.dsh/.lan_token',
  '/data/adb/dsha/rootfs/root/.dsh/.lan_token'
];

const BRIDGE_TOKEN_FILES = [
  '/root/.dsh/.bridge_token',
  '/data/adb/dsha/rootfs/root/.dsh/.bridge_token'
];

const LAUNCH_TOKEN_FILES = [
  '/root/.dsh/.launch_token',
  '/data/adb/dsha/rootfs/root/.dsh/.launch_token'
];

// 活动连接池（用于 Token 变更时主动断开旧会话）
const activeSockets = new Set();
let lastKnownToken = null;

// 自动检测与瞬间解冻唤醒后端
const PID_FILES = [
  '/root/.dsh/dsh.pid',
  '/data/adb/dsha/run/dsh.pid',
  '/data/adb/dsha/rootfs/root/.dsh/dsh.pid'
];

const FREEZER_LOG_FILES = [
  '/data/adb/dsha/run/idle-freezer.log',
  '/root/.dsh/idle-freezer.log',
  '/data/adb/dsha/rootfs/root/.dsh/idle-freezer.log'
];

function getLocalTimeString() {
  const d = new Date();
  const local = new Date(d.getTime() - d.getTimezoneOffset() * 60 * 1000);
  return local.toISOString().replace('T', ' ').slice(0, 19);
}

function logFreezer(action, msg) {
  try {
    const time = getLocalTimeString();
    const line = `[${time}] [${action}] ${msg}\n`;
    for (const logPath of FREEZER_LOG_FILES) {
      try {
        fs.appendFileSync(logPath, line, { mode: 0o666 });
        break;
      } catch (e) {}
    }
  } catch (e) {}
}

function getBackendPid() {
  for (const p of PID_FILES) {
    try {
      if (fs.existsSync(p)) {
        const pidStr = fs.readFileSync(p, 'utf8').trim();
        const pid = parseInt(pidStr, 10);
        if (pid && !isNaN(pid)) return pid;
      }
    } catch (e) {}
  }
  return null;
}

function ensureBackendAwake(trigger) {
  try {
    const pid = getBackendPid();
    if (!pid) return false;

    const statPath = `/proc/${pid}/stat`;
    if (!fs.existsSync(statPath)) return false;
    const statContent = fs.readFileSync(statPath, 'utf8');
    const parts = statContent.split(' ');
    const state = parts[2]; // 进程状态代码 (T 为 SIGSTOP 冻结挂起)

    if (state === 'T') {
      try {
        process.kill(pid, 'SIGCONT');
      } catch (e) {}

      // 原地同步解冻子进程树
      try {
        const childProcDirs = fs.readdirSync('/proc');
        for (const f of childProcDirs) {
          if (!/^\d+$/.test(f)) continue;
          try {
            const pstat = fs.readFileSync(`/proc/${f}/stat`, 'utf8');
            const pparts = pstat.split(' ');
            if (pparts[3] === String(pid) && pparts[2] === 'T') {
              process.kill(parseInt(f, 10), 'SIGCONT');
            }
          } catch (e) {}
        }
      } catch (e) {}

      // 原地清理休眠标记文件 (容器内与宿主双路径)
      try { fs.unlinkSync('/root/.dsh/freezer.state'); } catch (e) {}
      try { fs.unlinkSync('/data/adb/dsha/run/freezer.state'); } catch (e) {}

      const cleanTrigger = (trigger || '网络访问').toString().replace(/["'`\n\r]/g, ' ');
      logFreezer('WAKE', `主进程已原地解冻恢复 (PID: ${pid}) | 唤醒源: [${cleanTrigger}]`);

      // 异步通过 3095 桥通知常驻通知刷新
      const token = getBridgeToken();
      if (token) {
        http.get(`http://127.0.0.1:3095/app/freeze/state?token=${token}&frozen=0`, (res) => {
          res.resume();
        }).on('error', () => {});
      }
      return true;
    }
  } catch (e) {}
  return false;
}

// 3081 只向浏览器发放随机句柄。每个句柄对应一次独立的官方登录。
const SESSION_COOKIE = 'dsha_lan_session';
const MAX_SESSIONS = 256;
const sessions = new Map();
const clearCookies = [SESSION_COOKIE, 'dsha_lan_token', 'dsha_t'].map(name =>
  `${name}=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0`);

function trackSocket(socket) {
  // HTTP keep-alive 上的多个请求共用一条连接，只登记一次关闭回调。
  if (activeSockets.has(socket)) return;
  activeSockets.add(socket);
  socket.once('close', () => activeSockets.delete(socket));
}

// 恒定时间安全比对
function safeCompare(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  if (!a || !b) return false;
  const bufA = Buffer.from(a);
  const bufB = Buffer.from(b);
  if (bufA.length !== bufB.length) return false;
  return crypto.timingSafeEqual(bufA, bufB);
}

// 动态读取有效 LAN Token（优先读取 lan_token，回退 bridge_token）
function getCurrentToken() {
  for (const f of LAN_TOKEN_FILES) {
    try {
      // 写入中的空文件不能临时切换到另一种授权。
      return fs.readFileSync(f, 'utf8').trim();
    } catch (err) {
      if (err.code !== 'ENOENT') return '';
    }
  }
  for (const f of BRIDGE_TOKEN_FILES) {
    try {
      if (fs.existsSync(f)) {
        const t = fs.readFileSync(f, 'utf8').trim();
        if (t) return t;
      }
    } catch (e) {}
  }
  return '';
}

function getBridgeToken() {
  for (const f of BRIDGE_TOKEN_FILES) {
    try {
      if (fs.existsSync(f)) {
        const t = fs.readFileSync(f, 'utf8').trim();
        if (t) return t;
      }
    } catch (e) {}
  }
  return getCurrentToken();
}

// 解析 Cookie 字符串
function parseCookies(header) {
  const cookies = Object.create(null);
  if (!header) return cookies;
  const pairs = header.split(';');
  for (let i = 0; i < pairs.length; i++) {
    const p = pairs[i].trim();
    const eq = p.indexOf('=');
    if (eq > 0) {
      cookies[p.substring(0, eq).trim()] = p.substring(eq + 1).trim();
    }
  }
  return cookies;
}

// 提取客户端请求中的 Token
function extractPresentedToken(req) {
  try {
    const urlObj = new URL(req.url || '/', 'http://127.0.0.1');
    const queryToken = urlObj.searchParams.get('token') || urlObj.searchParams.get('dsha_t');
    if (queryToken) return { token: queryToken.trim(), source: 'query' };
  } catch (e) {}

  const headerToken = req.headers['x-dsha-token'] || req.headers['x-token'];
  if (headerToken && typeof headerToken === 'string') {
    return { token: headerToken.trim(), source: 'header' };
  }

  const cookies = parseCookies(req.headers.cookie);
  const cookieToken = cookies['dsha_lan_token'] || cookies['dsha_t'];
  if (cookieToken) {
    return { token: cookieToken.trim(), source: 'cookie' };
  }

  return { token: '', source: 'none' };
}

// 仅使用启动管理器提供的登录入口，不读取 DSH 凭据库或运行日志。
function getLaunchToken() {
  for (const f of LAUNCH_TOKEN_FILES) {
    try {
      if (fs.existsSync(f)) {
        const t = fs.readFileSync(f, 'utf8').trim();
        if (t && t.length >= 20) return t;
      }
    } catch (e) {}
  }
  return '';
}

// 用官方登录入口获取 Cookie，不跟随重定向，不向浏览器转发上游登录响应。
function openLogin(req, signal) {
  const token = getLaunchToken();
  if (!token) throw new Error('DSH 尚未就绪');
  const started = Date.now();
  return new Promise((resolve, reject) => {
    const login = http.get({
      hostname: BACKEND_HOST, port: BACKEND_PORT,
      path: '/?token=' + encodeURIComponent(token),
      headers: { 'user-agent': req.headers['user-agent'] || '' },
      signal: AbortSignal.any([signal, AbortSignal.timeout(15000)])
    }, response => {
      response.resume();
      const cookie = response.headers['set-cookie']?.find(value => /^dsh-auth-[\w-]+=[^;]+;/.test(value));
      const seconds = Number(cookie?.match(/;\s*Max-Age=(\d+)/i)?.[1]);
      if (response.statusCode !== 303 || !Number.isSafeInteger(seconds) || seconds <= 0) {
        reject(new Error('DSH 登录未完成'));
        return;
      }
      resolve({ cookie: cookie.split(';')[0], expiresAt: started + seconds * 1000 });
    });
    login.on('error', reject);
  });
}

function endSession(session) {
  sessions.delete(session.id);
  session.controller.abort();
  for (const socket of session.upgrades) socket.destroy();
}

function selectSession(req) {
  const token = checkTokenChange();
  if (!token || req.socket.destroyed) return;
  const presented = extractPresentedToken(req);
  const id = parseCookies(req.headers.cookie)[SESSION_COOKIE];
  const previous = sessions.get(id);
  const explicit = presented.source === 'header' || presented.source === 'query';
  if (explicit && !safeCompare(token, presented.token)) return;
  if (previous && previous.expiresAt > Date.now()) return previous;
  if (previous) endSession(previous);
  // 旧版明文 Cookie 仅允许在打开首页时迁移一次，后台轮询不能触发新登录。
  const migrate = !id && presented.source === 'cookie' && req.method === 'GET' &&
    req.url.split('?')[0] === '/' && safeCompare(token, presented.token);
  if (!explicit && !migrate) return;

  for (const candidate of sessions.values()) {
    if (candidate.expiresAt <= Date.now()) endSession(candidate);
  }
  if (sessions.size >= MAX_SESSIONS) throw new Error('登录数量已达上限');
  const session = { id: crypto.randomBytes(32).toString('base64url'), controller: new AbortController(),
    expiresAt: Infinity, upgrades: new Set(), login: null };
  sessions.set(session.id, session);
  return session;
}

async function prepare(req) {
  const session = selectSession(req);
  if (!session) return;
  const socket = req.socket;
  trackSocket(socket);
  const justWoken = ensureBackendAwake(req.headers.upgrade ? 'WebSocket握手' : 'HTTP请求');
  const { signal } = session.controller;
  try {
    if (justWoken) await new Promise(resolve => setTimeout(resolve, 50));
    signal.throwIfAborted();
    if (!session.login) {
      session.login = await openLogin(req, signal);
      checkTokenChange();
      signal.throwIfAborted();
      if (socket.destroyed) throw new Error('登录期间连接已关闭');
      session.expiresAt = session.login.expiresAt;
    }
    if (session.expiresAt <= Date.now()) throw new Error('登录已失效');
    const headers = { ...req.headers, host: AUTHORITY, origin: `http://${AUTHORITY}` };
    const cookies = (headers.cookie || '').split(';').map(pair => pair.trim()).filter(pair =>
      pair && !/^(?:dsh-auth-|dsh-remote-|(?:dsha_lan_token|dsha_t|dsha_lan_session)\s*=)/.test(pair));
    headers.cookie = [...cookies, session.login.cookie].join('; ');
    delete headers['x-token'];
    delete headers['x-dsha-token'];
    const bridgeToken = getBridgeToken();
    if (bridgeToken) headers['x-dsha-token'] = bridgeToken;
    return { session, headers, path: sanitizeUrlForBackend(req.url) };
  } catch (err) {
    endSession(session);
    throw err;
  }
}

function responseHeaders(req, response, session) {
  const headers = { ...response.headers };
  const cookies = (headers['set-cookie'] || []).filter(value =>
    !/^(?:dsh-auth-|dsh-remote-|dsha_lan_token=|dsha_t=|dsha_lan_session=)/.test(value));
  if (response.statusCode === 401) {
    endSession(session);
    cookies.push(...clearCookies);
  } else if (parseCookies(req.headers.cookie)[SESSION_COOKIE] !== session.id) {
    const ttl = Math.floor((session.expiresAt - Date.now()) / 1000);
    cookies.push(...clearCookies.slice(1), `${SESSION_COOKIE}=${session.id}; Path=/; HttpOnly; SameSite=Lax; Max-Age=${ttl}`);
    headers['cache-control'] = 'no-store';
  }
  if (cookies.length) headers['set-cookie'] = cookies;
  else delete headers['set-cookie'];
  return headers;
}

// 清洗 URL：彻底剥离发往后端的 token 与 dsha_t 参数，避免 3080 触发错误的 launchToken 比对
function sanitizeUrlForBackend(rawUrl) {
  try {
    const dummy = new URL(rawUrl || '/', 'http://127.0.0.1');
    let changed = false;
    if (dummy.searchParams.has('token')) {
      dummy.searchParams.delete('token');
      changed = true;
    }
    if (dummy.searchParams.has('dsha_t')) {
      dummy.searchParams.delete('dsha_t');
      changed = true;
    }
    if (!changed) return rawUrl;
    const q = dummy.searchParams.toString();
    return dummy.pathname + (q ? '?' + q : '') + dummy.hash;
  } catch (e) {
    return rawUrl;
  }
}

// 检查并处理 Token 变更（强杀所有活动长连接）
function checkTokenChange() {
  const current = getCurrentToken();
  if (lastKnownToken === null) {
    lastKnownToken = current;
    return current;
  }
  if (lastKnownToken !== current) {
    console.log(`[DSHA LAN Proxy] 检测到 Token 已变更！清除 ${sessions.size} 个登录并断开 ${activeSockets.size} 个存量连接...`);
    lastKnownToken = current;
    for (const session of sessions.values()) endSession(session);
    for (const socket of activeSockets) {
      try {
        socket.destroy();
      } catch (e) {}
    }
    activeSockets.clear();
  }
  return current;
}

// 注册 Linux SIGUSR1 信号监听
process.on('SIGUSR1', () => {
  console.log('[DSHA LAN Proxy] 收到 SIGUSR1 信号，立即热更 Token 并切断旧长连接');
  checkTokenChange();
});

// 友好未授权 HTML（401 解锁卡片）
function get401Html(reason) {
  return `<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>401 - DSHA 局域网访问授权</title>
<style>
  * { box-sizing: border-box; }
  body { margin: 0; padding: 20px; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; background: #0f172a; color: #f8fafc; display: flex; align-items: center; justify-content: center; min-height: 100vh; }
  .card { background: #1e293b; border: 1px solid #334155; border-radius: 16px; padding: 32px; max-width: 440px; width: 100%; box-shadow: 0 10px 25px rgba(0,0,0,0.5); text-align: center; }
  .icon { font-size: 48px; margin-bottom: 16px; }
  h2 { margin: 0 0 12px; font-size: 22px; font-weight: 600; color: #38bdf8; }
  p { margin: 0 0 20px; color: #94a3b8; font-size: 14px; line-height: 1.6; }
  .desc { background: rgba(56, 189, 248, 0.1); border: 1px solid rgba(56, 189, 248, 0.2); border-radius: 8px; padding: 10px; margin-bottom: 20px; font-size: 13px; color: #7dd3fc; }
  .input-group { display: flex; flex-direction: column; gap: 12px; margin-bottom: 16px; }
  input { background: #0f172a; border: 1px solid #475569; border-radius: 8px; padding: 12px 16px; color: #fff; font-size: 15px; outline: none; transition: border-color 0.2s; }
  input:focus { border-color: #38bdf8; }
  button { background: #0284c7; color: white; border: none; border-radius: 8px; padding: 12px; font-size: 15px; font-weight: 600; cursor: pointer; transition: background 0.2s; }
  button:hover { background: #0369a1; }
  .tip { font-size: 12px; color: #64748b; margin-top: 16px; }
</style>
</head>
<body>
<div class="card">
  <div class="icon">🔒</div>
  <h2>DSHA 局域网访问授权</h2>
  <div class="desc">${reason || '访问此页面需要提供最新的局域网访问 Token'}</div>
  <p>请在手机 DSHA 应用首页点击「局域网访问」查看或复制最新 Token，输入解锁访问：</p>
  <div class="input-group">
    <input type="password" id="tok" placeholder="输入最新局域网 Token" autofocus />
    <button onclick="login()">验证并解锁进入</button>
  </div>
  <div class="tip">提示：也可直接在浏览器地址栏末尾加上 <code>?token=你的Token</code> 访问。</div>
</div>
<script>
function login() {
  const v = document.getElementById('tok').value.trim();
  if (!v) return alert('请输入有效 Token');
  const u = new URL(window.location.href);
  u.searchParams.set('token', v);
  window.location.replace(u.toString());
}
document.getElementById('tok').addEventListener('keydown', (e) => { if (e.key === 'Enter') login(); });
</script>
</body>
</html>`;
}

function sendUnauthorized(req, res, message) {
  if (res.destroyed) return;
  const isHtmlRequest = (req.headers.accept || '').includes('text/html') || req.url === '/' || req.url.startsWith('/?');
  res.writeHead(401, {
    'Content-Type': isHtmlRequest ? 'text/html; charset=utf-8' : 'application/json; charset=utf-8',
    'Cache-Control': 'no-store, no-cache, must-revalidate',
    'Set-Cookie': clearCookies,
  });
  res.end(isHtmlRequest ? get401Html(message) : JSON.stringify({ error: 'Unauthorized', message }));
}

function forwardError(res) {
  if (res.destroyed) return;
  if (res.headersSent) { res.destroy(); return; }
  res.writeHead(502, { 'Content-Type': 'text/plain; charset=utf-8' });
  res.end(`DSHA LAN Proxy: 无法连接本地 DSH 服务 (127.0.0.1:${BACKEND_PORT})，请检查核心服务。`);
}

// 一个浏览器 Cookie 绑定一个 DSH Peer；同一设备的资源请求和重连复用此登录。
const server = http.createServer(async (req, res) => {
  let prepared;
  try { prepared = await prepare(req); }
  catch {
    forwardError(res);
    return;
  }
  if (res.destroyed || req.socket.destroyed) return;
  if (!prepared) {
    sendUnauthorized(req, res, '局域网访问凭据已失效或尚未提供，请重新登录。');
    return;
  }

  const { session, headers, path } = prepared;
  // 首页登录后先写入句柄再加载页面，确保并发请求携带同一身份，地址栏不保留 Token。
  if (req.method === 'GET' && req.url.startsWith('/?') && path !== req.url) {
    res.writeHead(303, responseHeaders(req, { statusCode: 303, headers: {
      location: path, 'cache-control': 'no-store', 'referrer-policy': 'no-referrer'
    } }, session));
    res.end();
    return;
  }
  headers['x-forwarded-for'] = req.socket.remoteAddress || '127.0.0.1';
  headers['x-forwarded-proto'] = 'http';
  headers['x-forwarded-host'] = req.headers['host'] || '';
  try {
    const proxyReq = http.request({ hostname: BACKEND_HOST, port: BACKEND_PORT, path, method: req.method, headers }, proxyRes => {
      if (res.destroyed || session.controller.signal.aborted) {
        proxyRes.destroy();
        res.destroy();
        return;
      }
      if (proxyRes.statusCode === 401 && path.split('?')[0] === '/') {
        proxyRes.resume();
        endSession(session);
        sendUnauthorized(req, res, 'DSH 登录已失效，请重新登录。');
        return;
      }
      res.writeHead(proxyRes.statusCode, responseHeaders(req, proxyRes, session));
      proxyRes.on('error', () => res.destroy());
      proxyRes.pipe(res);
    });
    proxyReq.on('error', () => forwardError(res));
    res.once('close', () => { if (!res.writableFinished) proxyReq.destroy(); });
    req.pipe(proxyReq);
  } catch { forwardError(res); }
});

// WebSocket 与 HTTP 使用同一个浏览器会话，重连不会再登记新的 DSH Peer。
server.on('upgrade', async (req, clientSocket, head) => {
  clientSocket.on('error', () => clientSocket.destroy());
  const reject = status => {
    if (!clientSocket.destroyed && !clientSocket.writableEnded) {
      clientSocket.end(`HTTP/1.1 ${status} ${http.STATUS_CODES[status]}\r\nConnection: close\r\nContent-Length: 0\r\n\r\n`);
    }
  };
  try {
    const prepared = await prepare(req);
    if (!prepared) return reject(401);
    if (clientSocket.destroyed) return;
    const { session, headers, path } = prepared;
    const upgrade = http.request({ hostname: BACKEND_HOST, port: BACKEND_PORT, path, headers, agent: false });
    clientSocket.once('close', () => upgrade.destroy());
    upgrade.on('error', () => reject(502));
    upgrade.on('response', response => {
      response.resume();
      if (response.statusCode === 401) endSession(session);
      reject(response.statusCode);
    });
    upgrade.on('upgrade', (response, backendSocket, upstreamHead) => {
      if (clientSocket.destroyed || session.controller.signal.aborted || response.statusCode !== 101) {
        backendSocket.destroy();
        return reject(502);
      }
      session.upgrades.add(clientSocket);
      clientSocket.once('close', () => {
        session.upgrades.delete(clientSocket);
        backendSocket.destroy();
      });
      backendSocket.on('error', () => clientSocket.destroy());
      backendSocket.once('close', () => clientSocket.end());
      const lines = ['HTTP/1.1 101 Switching Protocols'];
      for (const [key, value] of Object.entries(responseHeaders(req, response, session))) {
        for (const item of [].concat(value)) lines.push(`${key}: ${item}`);
      }
      clientSocket.write(lines.join('\r\n') + '\r\n\r\n', 'latin1');
      if (upstreamHead.length) clientSocket.write(upstreamHead);
      if (head.length) backendSocket.write(head);
      backendSocket.pipe(clientSocket);
      clientSocket.on('data', () => ensureBackendAwake('WebSocket交互数据帧'));
      clientSocket.pipe(backendSocket);
    });
    upgrade.end();
  } catch { reject(502); }
});

server.listen(LAN_PORT, '0.0.0.0', () => {
  lastKnownToken = getCurrentToken();
  console.log(`[DSHA LAN Proxy] 已启动，监听 0.0.0.0:${LAN_PORT}，转发至 127.0.0.1:${BACKEND_PORT}（按浏览器登录）`);
  console.log(`[DSHA LAN Proxy] 当前鉴权 Token: ${lastKnownToken ? '已加载' : '未设置，拒绝访问'}`);

  // ------------------------------------------------------------
  // 3080 本地内核网络敲门侦测看门狗 (Zero-Overhead TCP Backlog Snooper)
  // 当 DSH 主进程处于 SIGSTOP (T) 冻结态时，内核在底层仍然会完成 TCP 握手。
  // 此时 /proc/net/tcp 中 3080 的 rx_queue > 0。
  // 侦测到敲门信号瞬间原地唤醒，浏览器访问 3080 无感透明秒开！
  // 扫描周期按规范设为 1.5s 一次，兼顾秒开响应与零底噪。
  // ------------------------------------------------------------
  let isBacklogChecking = false;
  const hexPort3080 = ':' + BACKEND_PORT.toString(16).toUpperCase().padStart(4, '0');

  function checkBacklogLoop() {
    try {
      const pid = getBackendPid();
      if (!pid) {
        setTimeout(checkBacklogLoop, 1500);
        return;
      }
      const statPath = `/proc/${pid}/stat`;
      if (!fs.existsSync(statPath)) {
        setTimeout(checkBacklogLoop, 1500);
        return;
      }
      const pstat = fs.readFileSync(statPath, 'utf8');
      const pparts = pstat.split(' ');
      const isFrozen = (pparts[2] === 'T');

      if (!isFrozen) {
        // 未休眠时 1.5 秒检测一次，CPU 占用完全为 0
        setTimeout(checkBacklogLoop, 1500);
        return;
      }

      // 休眠状态下：检查 /proc/net/tcp 队列
      const tcpContent = fs.readFileSync('/proc/net/tcp', 'utf8');
      let incomingCount = 0;
      for (const line of tcpContent.split('\n')) {
        if (line.includes(hexPort3080) && line.includes(' 0A ')) {
          const parts = line.trim().split(/\s+/);
          if (parts[4]) {
            const q = parts[4].split(':');
            incomingCount = parseInt(q[1] || '0', 16);
          }
          break;
        }
      }

      if (incomingCount > 0) {
        // 发现浏览器在敲门！立即解冻！
        ensureBackendAwake(`浏览器访问3080(${incomingCount}个请求敲门)`);
        setTimeout(checkBacklogLoop, 1500);
        return;
      }

      // 处于休眠中但尚无请求：1.5s 周期轮询
      setTimeout(checkBacklogLoop, 1500);
    } catch (e) {
      setTimeout(checkBacklogLoop, 1500);
    }
  }

  // 延后启动看门狗循环 (1.5s)
  setTimeout(checkBacklogLoop, 1500);
});
