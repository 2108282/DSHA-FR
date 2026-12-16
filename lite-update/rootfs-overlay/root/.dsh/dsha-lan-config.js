#!/usr/bin/env node
'use strict';

// LAN advertisement is separate from the loopback listener and browser authentication.
const net = require('node:net');
const os = require('node:os');

function interfacePriority(name) {
  if (/^(wlan|wifi)/i.test(name)) return 0;
  if (/^eth/i.test(name)) return 1;
  if (/^radio/i.test(name)) return 2;
  return -1; // Never accidentally advertise the cellular or VPN interface.
}

function isPrivateLanAddress(address) {
  if (net.isIP(address) !== 4) return false;
  const [a, b] = address.split('.').map(Number);
  return a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168);
}

function selectLanAddress(interfaces) {
  const candidates = [];
  for (const [name, rows] of Object.entries(interfaces || {})) {
    const priority = interfacePriority(name);
    if (priority < 0) continue;
    for (const row of rows || []) {
      if (row.internal || !isPrivateLanAddress(row.address)) continue;
      if (row.family !== 'IPv4' && row.family !== 4) continue;
      const number = row.address.split('.').reduce((value, part) => value * 256 + Number(part), 0);
      candidates.push({ name, priority, address: row.address, number });
    }
  }
  candidates.sort((a, b) => a.priority - b.priority ||
    (a.name < b.name ? -1 : a.name > b.name ? 1 : 0) || a.number - b.number);
  return candidates[0]?.address || '';
}

function localAuthUrl(startupUrl, port) {
  if (!/^[0-9]+$/.test(String(port)) || Number(port) < 1 || Number(port) > 65535) return '';
  try {
    const url = new URL(startupUrl);
    const tokens = url.searchParams.getAll('token');
    if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password ||
        tokens.length !== 1 || !/^[A-Za-z0-9_-]{43}$/.test(tokens[0])) return '';
    // The APK always connects locally, even when DSH prints its public 3081 URL.
    return `http://127.0.0.1:${Number(port)}/?token=${tokens[0]}`;
  } catch { return ''; }
}

module.exports = { interfacePriority, isPrivateLanAddress, selectLanAddress, localAuthUrl };

if (require.main === module) {
  const [operation, ...args] = process.argv.slice(2);
  if (operation === 'address') {
    process.stdout.write(selectLanAddress(os.networkInterfaces()));
  } else if (operation === 'local-url') {
    const url = localAuthUrl(args[1], args[0]);
    if (url) process.stdout.write(url);
    else process.exitCode = 1;
  } else {
    process.stderr.write('Usage: dsha-lan-config.js address | local-url <port> <startup-url>\n');
    process.exitCode = 1;
  }
}
