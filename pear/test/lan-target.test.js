const { test } = require('node:test')
const assert = require('node:assert/strict')
const lanTarget = require('../lan-target')

const local = '192.168.4.10'
const wired = { family: 'IPv4', internal: false, address: local, netmask: '255.255.252.0', cidr: local + '/22' }
const interfaces = { eth0: [wired], tailscale0: [{ ...wired, address: '100.80.0.10', netmask: '255.255.255.255' }] }
const peer = (host, port = 49737) => ({ host, port })
const phone = peer('192.168.7.21')

test('one same-subnet candidate, not the VPN or a public address, on the HyperDHT port', () => {
  const selected = lanTarget(local, interfaces, [peer('100.80.0.11'), phone, peer('203.0.113.2'), phone])
  assert.deepEqual(selected, phone)
  assert.notEqual(selected, phone)
  assert.equal(lanTarget(local, interfaces, [phone, peer('192.168.4.22')]), null)
  assert.equal(lanTarget(local, interfaces, [peer(phone.host, 12345)]), null)
  assert.equal(lanTarget(local, interfaces, [peer(phone.host, '49737')]), null)
})

test('reject subnet boundaries, other subnets, own addresses, non-private interfaces and tunnels', () => {
  const all = { ...interfaces, eth1: [{ ...wired, address: '192.168.7.45' }] }
  for (const host of [local, '192.168.7.45', '192.168.4.0', '192.168.7.255', '192.168.3.255', '192.168.8.1']) {
    assert.equal(lanTarget(local, all, [peer(host)]), null, host)
  }
  for (const base of ['10.0.1', '172.16.0', '172.31.255', '192.168.0', '172.15.1', '172.32.1', '100.90.1', '203.0.113']) {
    const address = base + '.1'
    const net = { en0: [{ address, family: 'IPv4', internal: false, netmask: '255.255.255.252' }] }
    const candidate = peer(base + '.2')
    assert.deepEqual(lanTarget(address, net, [candidate]), /^(10|172\.(16|31)|192)\./.test(base) ? candidate : null, base)
  }
  assert.equal(lanTarget(local, { tun0: [wired] }, [phone]), null)
})

test('fail closed on bad masks, missing or ambiguous interfaces, and malformed addresses', () => {
  for (const netmask of ['255.254.0.0', '255.255.0.128', '255.255.255.254', '255.255.255.255', null, '255.255.256.0']) {
    assert.equal(lanTarget(local, { eth0: [{ ...wired, netmask }] }, [phone]), null)
  }
  for (const net of [null, {}, { eth0: null }, { eth0: [wired, wired] }, { eth0: [{ ...wired, internal: true }] }]) {
    assert.equal(lanTarget(local, net, [phone]), null)
  }
  for (const host of ['192.168.004.3', '192.168.4.3\n', '192.168.4.256', '192.168.4.3:80', '192.168.4', null]) {
    assert.equal(lanTarget(local, interfaces, [peer(host), phone]), null)
  }
  for (const bad of [null, {}, [], [null], [phone, {}]]) assert.equal(lanTarget(local, interfaces, bad), null)
})
