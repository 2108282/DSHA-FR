#!/usr/bin/env node
/**
 * DSHA 局域网反向代理守护服务 (DSHA LAN Proxy Daemon - Universal Edition)
 * 监听 0.0.0.0:3081 -> 转发至 127.0.0.1:3080
 *
 * 核心设计原则（KernelSU / Magisk 通用，零侵入官方核心）：
 * 1. 【原生鉴权】：登录、匿名配对、QR、signedCookie 与 API/WS 权限均由 DSH 管理。
 * 2. 原样传递浏览器 Host、Origin、path/query、Cookie 和 DSH Set-Cookie，不替换用户身份。
 * 3. 只清理逐跳与不可信转发头；当前外部地址的来源信任由 DSH 宿主部署适配层校验。
 * 4. DSH 返回 401/403 时原样透传；超时、断连或错误均不自动授权或重放请求。
 * 5. 【全双工流与 WebSocket 穿透】：完整支持 Terminal、Remote Mux (/api/remote.mux) 及 EventSource 长连接；
 * 6. 仅从通过代理入口检查的 HTTP/WS 流量唤醒，不以 3080 队列或探活为依据。
 */

const http = require('http');
const fs = require('fs');
const net = require('net');
const os = require('os');

const LAN_PORT = parseInt(process.env.LAN_PORT || '3081', 10);
// 生产使用 wildcard 持续监听；LAN_DYNAMIC=1 按当前 LAN 接口约束每次 HTTP/WS 入站。
const LAN_HOST = process.env.LAN_HOST || '0.0.0.0';
const LAN_DYNAMIC = process.env.LAN_DYNAMIC === '1';
const selectLanAddress = LAN_DYNAMIC ? require('./dsha-lan-config.js').selectLanAddress : null;
const BACKEND_PORT = parseInt(process.env.DSH_PORT || '3080', 10);
const BACKEND_HOST = '127.0.0.1';

const BRIDGE_TOKEN_FILES = [
  '/root/.dsh/.bridge_token',
  '/data/adb/dsha/rootfs/root/.dsh/.bridge_token'
];

// 自动检测与瞬间解冻唤醒后端
const PID_FILES = [
  '/root/.dsh/dsh.pid',
  '/data/adb/dsha/run/dsh.pid',
  '/data/adb/dsha/rootfs/root/.dsh/dsh.pid'
];

// 统一以容器内实体 /root/.dsh/idle-freezer.log 为准（宿主 run 路径为指向它的软链）。
const FREEZER_LOG_FILES = [
  '/root/.dsh/idle-freezer.log',
  '/data/adb/dsha/rootfs/root/.dsh/idle-freezer.log',
  '/data/adb/dsha/run/idle-freezer.log'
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
    const noFollow = fs.constants.O_NOFOLLOW || 0;
    const appendFlags = fs.constants.O_WRONLY | fs.constants.O_APPEND | fs.constants.O_CREAT | noFollow;
    const trimFlags = fs.constants.O_RDWR | noFollow;
    for (const logPath of FREEZER_LOG_FILES) {
      let fd;
      try {
        const dir = logPath.slice(0, logPath.lastIndexOf('/'));
        if (!fs.lstatSync(dir).isDirectory()) continue;
        fd = fs.openSync(logPath, appendFlags, 0o600);
        const st = fs.fstatSync(fd);
        if (!st.isFile()) {
          fs.closeSync(fd);
          fd = undefined;
          continue;
        }
        fs.writeSync(fd, line);
        fs.closeSync(fd);
        fd = undefined;
        try {
          const tfd = fs.openSync(logPath, trimFlags);
          try {
            const tst = fs.fstatSync(tfd);
            if (tst.isFile() && tst.size > 512000) {
              const buf = Buffer.allocUnsafe(tst.size);
              const read = fs.readSync(tfd, buf, 0, tst.size, 0);
              if (read > 512000) {
                const start = Math.max(0, read - 204800);
                fs.ftruncateSync(tfd, 0);
                fs.writeSync(tfd, buf, start, read - start, 0);
              }
            }
          } finally {
            fs.closeSync(tfd);
          }
        } catch (e) {}
        break;
      } catch (e) {
        if (fd !== undefined) { try { fs.closeSync(fd); } catch (_) {} }
      }
    }
  } catch (e) {}
}

function getBackendPid() {
  for (const p of PID_FILES) {
    try {
      if (fs.existsSync(p)) {
        const pidStr = fs.readFileSync(p, 'utf8').trim();
        if (/^[1-9]\d{0,8}$/.test(pidStr) && Number(pidStr) > 1) return Number(pidStr);
      }
    } catch (e) {}
  }
  return null;
}

function resumeFrozenChildren(pid) {
  const list = '/root/.dsh/freezer-v1/children';
  let children;
  try {
    // 空名单也有意义：未由冻结脚本暂停的作业必须保持原状。
    children = fs.readFileSync(list, 'utf8').split('\n').filter(Boolean).map(line => {
      if (!/^[1-9]\d{0,8} \d+$/.test(line)) throw new Error('invalid child identity');
      return line.split(' ');
    });
  } catch (err) {
    if (err.code !== 'ENOENT') return false;
    // 仅兼容升级前已经冻结、没有身份清单的核心。
    if (!fs.existsSync('/root/.dsh/freezer.state') && !fs.existsSync('/data/adb/dsha/run/freezer.state')) return false;
    children = fs.readdirSync('/proc').filter(f => /^[1-9]\d{0,8}$/.test(f)).map(f => [f]);
  }
  for (const [child, ticks] of children) {
    try {
      const stat = fs.readFileSync(`/proc/${child}/stat`, 'utf8');
      const fields = stat.slice(stat.lastIndexOf(') ') + 2).split(' ');
      if (fields[1] !== String(pid) || fields[0] !== 'T' || (ticks && fields[19] !== ticks)) continue;
      process.kill(Number(child), 'SIGCONT');
    } catch (err) {
      if (err.code !== 'ENOENT' && err.code !== 'ESRCH') return false;
    }
  }
  return true;
}

function ensureBackendAwake(trigger) {
  try {
    const pid = getBackendPid();
    if (!pid) return false;

    const statPath = `/proc/${pid}/stat`;
    if (!fs.existsSync(statPath)) return false;
    const statContent = fs.readFileSync(statPath, 'utf8');
    const parts = statContent.slice(statContent.lastIndexOf(') ') + 2).split(' ');
    const state = parts[0]; // comm 可以包含空格

    if (state === 'T') {
      // 旧 PID 文件不能恢复被复用的无关进程。显式手动测试可能没有 Host 快照。
      const args = fs.readFileSync(`/proc/${pid}/cmdline`, 'utf8').split('\0');
      if (!args.some((s, i) => s === '/usr/local/lib/node_modules/@deepseek-ai/dsh/lib/bin.js' && args[i + 1] === 'web')) return false;
      // 先恢复匹配的子进程。失败保留主进程和恢复清单供下一次显式进入重试。
      if (!resumeFrozenChildren(pid)) return false;
      try {
        process.kill(pid, 'SIGCONT');
      } catch (e) { return false; }

      // APK 桥若尚未恢复，仍须把深睡后的时钟变化交给 Host 重新校准。
      if (/^\d+$/.test(parts[19])) {
        try {
          const path = '/root/.dsh/freezer-v1/resume';
          fs.writeFileSync(path + '.lan', `1 ${pid} ${parts[19]}\n`, { mode: 0o600 });
          fs.renameSync(path + '.lan', path);
        } catch (e) {}
      }
      // 原地清理休眠标记文件 (容器内与宿主双路径)
      try { fs.unlinkSync('/root/.dsh/freezer.state'); } catch (e) {}
      try { fs.unlinkSync('/data/adb/dsha/run/freezer.state'); } catch (e) {}

      const cleanTrigger = (trigger || '网络访问').toString().replace(/["'`\n\r]/g, ' ');
      logFreezer('WAKE', `主进程已原地解冻恢复 (PID: ${pid}) | 唤醒源: [${cleanTrigger}]`);

      // 异步通过 3095 桥通知常驻通知刷新
      const token = getBridgeToken();
      if (token) {
        http.get(`http://127.0.0.1:3095/app/freeze/state?token=${encodeURIComponent(token)}&frozen=0`, (res) => {
          res.resume();
        }).on('error', () => {});
      }
      return true;
    }
  } catch (e) {}
  return false;
}

// 不回退 LAN/launch Token，不向浏览器或 DSH 业务请求注入桥凭据。
function getBridgeToken() {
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

const HOP_HEADERS = ['connection', 'keep-alive', 'proxy-authenticate', 'proxy-authorization',
  'proxy-connection', 'te', 'trailer', 'transfer-encoding', 'upgrade'];

function connectionTokens(headers) {
  return String(headers.connection || '').toLowerCase().split(',').map(value => value.trim()).filter(Boolean);
}

function forwardHeaders(original, upgrade = false) {
  const headers = { ...original };
  for (const name of [...connectionTokens(original), ...HOP_HEADERS]) delete headers[name];
  if (upgrade && original.upgrade) {
    headers.connection = 'Upgrade';
    headers.upgrade = original.upgrade;
  }
  return headers;
}

function requestHeaders(req, upgrade = false) {
  const headers = forwardHeaders(req.headers, upgrade);
  // 不允许客户端通过任意 X-Forwarded-Host/Forwarded 获得 DSH 信任。
  for (const name of Object.keys(headers)) {
    if (name === 'forwarded' || name.startsWith('x-forwarded-')) delete headers[name];
  }
  return headers;
}

// 仅检查 authority 语法，绝不替代 DSH 的 Host/Origin 信任判断。
function validRequest(req) {
  const host = req.headers.host;
  if (typeof host !== 'string' || host.length > 260 || !req.url.startsWith('/')) return false;
  const authorities = req.rawHeaders.filter((value, index) => index % 2 === 0 && value.toLowerCase() === 'host');
  if (authorities.length !== 1) return false;
  const match = /^(\[[^\]]+\]|[a-zA-Z0-9.-]+)(?::([0-9]{1,5}))?$/.exec(host);
  if (!match || (match[2] && (+match[2] < 1 || +match[2] > 65535))) return false;
  const name = match[1];
  if (name.startsWith('[')) {
    if (net.isIP(name.slice(1, -1)) !== 6) return false;
  } else if (name.length > 253 || !name.replace(/\.$/, '').split('.').every(label =>
    label.length <= 63 && /^[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?$/.test(label))) return false;
  // 不允许逐跳清理身份/来源安全头：Host 可能被 Node 补成 loopback，
  // Origin 或 Fetch Metadata 被剥离也会改变原生来源判断。
  return !connectionTokens(req.headers).some(name => ['host', 'origin', 'cookie', 'sec-fetch-site'].includes(name));
}

// wildcard 不等于允许 loopback/蜂窝/VPN 入站；换网后无需重启，直接使用当前 LAN IPv4。
function currentLanRequest(req) {
  if (!LAN_DYNAMIC) return true; // 兼容旧直接调用；生产管理器必须启用动态边界。
  try {
    const address = selectLanAddress(os.networkInterfaces());
    const local = String(req.socket.localAddress || '').replace(/^::ffff:/i, '');
    return !!address && req.headers.host === `${address}:${LAN_PORT}` && local === address;
  } catch { return false; }
}

// 只限制获得上游响应头的时间；长流/WS 建立后不设空闲超时，也从不重放。
function waitForHeaders(request) {
  let timer;
  let settled = false;
  // 上传本身允许背压流式传输；完整送出请求后才开始等待响应头。
  request.once('finish', () => {
    if (!settled) timer = setTimeout(() => request.destroy(new Error('DSH response timeout')), 15000);
  });
  const clear = () => { settled = true; clearTimeout(timer); };
  request.once('response', clear);
  request.once('upgrade', clear);
  request.once('error', clear);
  request.once('close', clear);
}

function forwardError(res) {
  if (res.destroyed) return;
  if (res.headersSent) { res.destroy(); return; }
  res.writeHead(502, { 'Content-Type': 'text/plain; charset=utf-8' });
  res.end(`DSHA LAN Proxy: 无法连接本地 DSH 服务 (127.0.0.1:${BACKEND_PORT})，请检查核心服务。`);
}

// DSH 接收真实浏览器凭据；代理不创建 Peer、不持有登录状态、不改写登录响应。
const server = http.createServer((req, res) => {
  if (!validRequest(req)) {
    res.writeHead(400, { 'Content-Type': 'text/plain; charset=utf-8', connection: 'close' });
    res.end('DSHA LAN Proxy: Invalid request authority');
    req.resume();
    return;
  }
  if (!currentLanRequest(req)) {
    res.writeHead(403, { 'Content-Type': 'text/plain; charset=utf-8', connection: 'close' });
    res.end('DSHA LAN Proxy: LAN interface unavailable or mismatched');
    req.resume();
    return;
  }
  ensureBackendAwake('HTTP请求');
  let response;
  try {
    const proxyReq = http.request({ hostname: BACKEND_HOST, port: BACKEND_PORT,
      path: req.url, method: req.method, headers: requestHeaders(req) }, proxyRes => {
      response = proxyRes;
      if (res.destroyed) { proxyRes.destroy(); return; }
      res.writeHead(proxyRes.statusCode, proxyRes.statusMessage, forwardHeaders(proxyRes.headers));
      proxyRes.on('error', () => res.destroy());
      proxyRes.on('aborted', () => res.destroy());
      proxyRes.pipe(res);
    });
    proxyReq.on('error', () => forwardError(res));
    waitForHeaders(proxyReq);
    const abort = () => { proxyReq.destroy(); response?.destroy(); };
    req.once('aborted', abort);
    req.once('error', abort);
    res.once('close', () => { if (!res.writableFinished) abort(); });
    req.pipe(proxyReq);
  } catch { forwardError(res); }
});

function writeSocketHeaders(socket, response, upgrade = false) {
  const headers = forwardHeaders(response.headers, upgrade);
  if (!upgrade) headers.connection = 'close';
  const lines = [`HTTP/1.1 ${response.statusCode} ${response.statusMessage || http.STATUS_CODES[response.statusCode] || ''}`];
  for (const [key, value] of Object.entries(headers)) {
    for (const item of [].concat(value)) lines.push(`${key}: ${item}`);
  }
  socket.write(lines.join('\r\n') + '\r\n\r\n', 'latin1');
}

// WebSocket 与 HTTP 原样使用同一 browser signedCookie；失败响应保留原生状态/头/正文。
server.on('upgrade', (req, clientSocket, head) => {
  let sent = false;
  let backendSocket;
  let response;
  const earlyChunks = [];
  let earlyBytes = head.length;
  clientSocket.on('error', () => clientSocket.destroy());
  const reject = status => {
    if (sent) { clientSocket.destroy(); return; }
    if (!clientSocket.destroyed && !clientSocket.writableEnded) {
      sent = true;
      clientSocket.end(`HTTP/1.1 ${status} ${http.STATUS_CODES[status]}\r\nConnection: close\r\nContent-Length: 0\r\n\r\n`);
    }
  };
  if (!validRequest(req)) return reject(400);
  if (!currentLanRequest(req)) return reject(403);
  if (earlyBytes > 65536) return reject(413);
  ensureBackendAwake('WebSocket握手');
  try {
    const upgrade = http.request({ hostname: BACKEND_HOST, port: BACKEND_PORT,
      path: req.url, method: req.method, headers: requestHeaders(req, true), agent: false });
    clientSocket.once('close', () => {
      upgrade.destroy();
      backendSocket?.destroy();
      response?.destroy();
      earlyChunks.length = 0;
    });
    // 握手等待期也必须读取 FIN。pause 会让客户端取消无法及时关闭上游。
    // 仅有界暂存提前到达的帧；101 后按 head/帧顺序接入正常背压管道。
    const bufferEarly = chunk => {
      if (sent) return;
      earlyBytes += chunk.length;
      if (earlyBytes > 65536) {
        reject(413);
        upgrade.destroy();
      } else earlyChunks.push(chunk);
    };
    clientSocket.on('data', bufferEarly);
    clientSocket.once('end', () => {
      if (!sent) clientSocket.destroy();
      else backendSocket?.end();
    });
    upgrade.on('error', () => reject(502));
    waitForHeaders(upgrade);
    upgrade.on('response', upstream => {
      response = upstream;
      if (clientSocket.destroyed) { upstream.destroy(); return; }
      sent = true;
      clientSocket.removeListener('data', bufferEarly);
      earlyChunks.length = 0;
      writeSocketHeaders(clientSocket, upstream);
      upstream.on('error', () => clientSocket.destroy());
      upstream.on('aborted', () => clientSocket.destroy());
      upstream.pipe(clientSocket);
    });
    upgrade.on('upgrade', (upstream, socket, upstreamHead) => {
      backendSocket = socket;
      if (clientSocket.destroyed || upstream.statusCode !== 101) {
        socket.destroy();
        return reject(502);
      }
      clientSocket.pause();
      clientSocket.removeListener('data', bufferEarly);
      sent = true;
      socket.on('error', () => clientSocket.destroy());
      socket.once('close', () => clientSocket.end());
      writeSocketHeaders(clientSocket, upstream, true);
      if (upstreamHead.length) clientSocket.write(upstreamHead);
      if (head.length) socket.write(head);
      for (const chunk of earlyChunks) socket.write(chunk);
      earlyChunks.length = 0;
      socket.pipe(clientSocket);
      clientSocket.on('data', () => ensureBackendAwake('WebSocket交互数据帧'));
      clientSocket.pipe(socket);
    });
    upgrade.end();
  } catch { reject(502); }
});

// 兼容旧管理器信号，并避免 Node SIGUSR1 默认开启 inspector；凭据生命周期完全由 DSH 管理。
process.on('SIGUSR1', () => {
  console.log('[DSHA LAN Proxy] 原生鉴权由 DSH 管理，无代理 Token 或登录状态需要热更');
});

server.listen(LAN_PORT, LAN_HOST, () => {
  console.log(`[DSHA LAN Proxy] 已启动，监听 ${LAN_HOST}:${LAN_PORT}，转发至 127.0.0.1:${BACKEND_PORT}（DSH 原生鉴权）`);

  // 本机入口由 APK 显式 wake；任意程序都能产生 TCP backlog，不能据此推断用户意图。
});
