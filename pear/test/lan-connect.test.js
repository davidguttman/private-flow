const { test } = require('node:test')
const assert = require('node:assert/strict')
const enableLan = require('../lan-connect')

const phone = { host: '192.168.5.7', port: 49737 }
const wan = '203.0.113.4'

function harness () {
  const selected = [], pings = [], routes = [], logs = []
  const dht = {
    host: wan, io: { serverSocket: {} },
    ping (...args) {
      pings.push(args)
      return new Promise((resolve, reject) => { dht.reply = resolve; dht.timeout = reject })
    }
  }
  const server = {
    async accept (key) { return this === server && key === 'allowed' },
    async _addHandshake (key, payload, client) {
      if (key === 'blocked') return null
      const accepted = await this.accept(key, payload, client)
      return {
        accepted, lanPending: true, firewalled: false, rawStream: {},
        onsocket (...args) { routes.push(args) },
        ...payload.flags
      }
    }
  }
  enableLan(server, dht, addresses => {
    selected.push(addresses)
    return addresses[0]
  }, label => logs.push(label()))
  const connect = ({ key = 'allowed', host = wan, addresses4 = [phone], flags, direct = false } = {}) =>
    server._addHandshake(key, { addresses4, flags }, { host }, {}, direct)
  return { connect, server, dht, pings, routes, selected, logs }
}

test('one bounded ping races, but never delays, the normal handshake', async () => {
  const { connect, dht, pings, routes, logs } = harness()
  const hs = await connect()
  assert.equal(hs.accepted, true)
  assert.deepEqual(routes, [])
  await connect() // global throttle
  assert.deepEqual(pings, [[phone, { socket: dht.io.serverSocket, ttl: 1, retry: false }]])
  dht.reply()
  await Promise.resolve()
  assert.deepEqual(routes, [[dht.io.serverSocket, phone.port, phone.host]])
  assert.deepEqual(logs, ['lan ping started', 'lan ping answered'])
})

test('only accepted, pending LAN handshakes behind the same public IP can select a target', async () => {
  const { connect, dht, selected, pings, logs } = harness()
  assert.equal(await connect({ key: 'blocked' }), null)
  assert.equal((await connect({ key: 'busy' })).accepted, false)
  await connect({ direct: true })
  await connect({ host: '198.51.100.7' })
  await connect({ flags: { lanPending: false } })
  dht.host = null
  await connect({ host: null })
  assert.deepEqual(selected, [])
  assert.deepEqual(logs, [])
  dht.host = wan
  await connect({ addresses4: [] })
  assert.deepEqual(logs, ['lan no target'])
  assert.deepEqual(pings, [])
})

test('late answers cannot replace a winning route or reopen a stopped connection', async () => {
  for (const flags of [
    { aborted: true }, { rawStream: null }, { rawStream: { destroyed: true } },
    { rawStream: { connected: true } }, { lanPending: false }, { closing: true }, { suspended: true }
  ]) {
    const { server, connect, dht, routes } = harness()
    const hs = await connect()
    Object.assign(hs, flags)
    server.suspended = flags.suspended
    server.closed = flags.closing
    dht.reply()
    await Promise.resolve()
    assert.deepEqual(routes, [])
  }
})

test('timeouts, missing hooks and synchronous errors leave default behavior intact', async () => {
  const { connect, dht, routes, logs } = harness()
  await connect()
  dht.timeout(new Error('sensitive'))
  await new Promise(resolve => setImmediate(resolve))
  assert.deepEqual(routes, [])
  assert.deepEqual(logs, ['lan ping started', 'lan ping failed'])
  const h = harness()
  h.dht.ping = () => { throw new Error('sensitive') }
  assert.equal((await h.connect()).accepted, true)
  const stub = { accept: () => true }
  enableLan(stub, {})
  assert.equal(stub.accept(), true)
})

test('a network change or stream teardown invalidates an in-flight LAN ping', async () => {
  for (const change of [
    (dht, hs) => { hs.rawStream.destroying = true },
    dht => { dht.host = '198.51.100.7' },
    dht => { dht.io.serverSocket = {} }
  ]) {
    const { connect, dht, routes } = harness()
    change(dht, await connect())
    dht.reply()
    await Promise.resolve()
    assert.deepEqual(routes, [])
  }
})
