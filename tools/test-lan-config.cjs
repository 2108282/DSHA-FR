const test = require('node:test');
const assert = require('node:assert/strict');
const { selectLanAddress, isPrivateLanAddress, localAuthUrl } = require('../rootfs-overlay/root/.dsh/dsha-lan-config.js');
const row = address => ({ address, family: 'IPv4', internal: false });

test('only private LAN interfaces are advertised; Wi-Fi wins deterministically', () => {
  const interfaces = {
    rmnet0: [row('10.20.0.1')], tun0: [row('10.8.0.1')],
    eth0: [row('192.168.0.8')], wlan1: [row('192.168.1.20')],
    wlan0: [row('192.168.1.10'), row('192.168.1.2')],
  };
  assert.equal(selectLanAddress(interfaces), '192.168.1.2');
  assert.equal(selectLanAddress(Object.fromEntries(Object.entries(interfaces).reverse())), '192.168.1.2');
  assert.equal(selectLanAddress({ rmnet0: [row('10.20.0.1')] }), '');
  assert.equal(selectLanAddress({ eth0: [row('172.31.0.2')] }), '172.31.0.2');
});

test('wildcards, loopback, public 172 addresses and IPv6 do not become LAN authority', () => {
  for (const address of ['0.0.0.0', '127.0.0.1', '172.15.0.1', '172.32.0.1', '8.8.8.8', '::1', '192.168.1.999']) {
    assert.equal(isPrivateLanAddress(address), false);
  }
  assert.equal(selectLanAddress({ wlan0: [{ ...row('192.168.1.1'), internal: true }] }), '');
});

test('public startup URL is converted to the APK loopback URL, not reused as its destination', () => {
  const token = 'a'.repeat(43);
  assert.equal(localAuthUrl(`http://192.168.1.2:3081/?token=${token}`, '3088'), `http://127.0.0.1:3088/?token=${token}`);
  assert.equal(localAuthUrl(`https://example.test/dsh/?token=${token}`, 3080), `http://127.0.0.1:3080/?token=${token}`);
  assert.equal(localAuthUrl(`http://127.0.0.1:3080/?token=${token}`, 3080), `http://127.0.0.1:3080/?token=${token}`);
  for (const url of ['not a URL', `file:///tmp/?token=${token}`, `http://user@h/?token=${token}`, `http://h/?token=${token}&token=${token}`, 'http://h/?token=short']) {
    assert.equal(localAuthUrl(url, 3080), '');
  }
  for (const port of ['', '0', '65536', '3080;bad']) assert.equal(localAuthUrl(`http://h/?token=${token}`, port), '');
});
