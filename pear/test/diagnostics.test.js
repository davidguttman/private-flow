const { test } = require('node:test')
const assert = require('node:assert/strict')
const { readFileSync } = require('node:fs')
const { runInNewContext } = require('node:vm')
const { EventEmitter } = require('node:events')
const { identity, frame } = require('../protocol')

const host = readFileSync(require.resolve('../host'), 'utf8')
const code = 'abcdef01'.repeat(4)
const key = identity(code).publicKey
const wan = '203.0.113.42'
const lan = '192.168.50.200'
const cgnat = '100.104.12.23'

// Exercise the host callbacks without a network, keys on disk, or a live bridge.
function harness () {
  const logs = []
  const state = { logs, enabled: false }
  class DHT {
    static keyPair () { return { publicKey: Buffer.alloc(32) } }
    createServer (hooks, serve) {
      this.host = wan
      return Object.assign(state, hooks, { serve, listen () {} })
    }
  }
  const modules = {
    hyperdht: DHT, './protocol': require('../protocol'), 'bare-path': require('node:path'),
    'bare-os': require('node:os'), './lan-target': require('../lan-target'), './lan-connect': require('../lan-connect'),
    'bare-net': { createConnection: () => ({
      write () {}, destroy () {},
      async * [Symbol.asyncIterator] () { yield Buffer.from('HTTP/1.0 200 OK\r\nContent-Length: 6\r\n\r\nsecret') }
    }) },
    'bare-fs': {
      existsSync: path => state.enabled && path === '/private/trace-connections',
      readFileSync: path => {
        if (path.endsWith('/seed')) return Buffer.alloc(32)
        if (path.endsWith('/pairing.json')) return JSON.stringify({ code, expires: Date.now() / 1000 + 60 })
        return '[]'
      }
    }
  }
  runInNewContext(host, {
    Bare: { argv: ['bare', 'host.js', '/private', '12345'] },
    Buffer, setTimeout, clearTimeout, require: name => modules[name],
    console: { log () {}, error: (...args) => logs.push(args.join(' ')) }
  })
  return state
}

test('authorized handshakes log categories only while the marker exists', () => {
  const s = harness()
  const payload = { addresses4: [{ host: lan, port: 43210 }, { host: cgnat }], secret: code }
  assert.equal(s.firewall(key), false)
  assert.equal(s.accept(key, payload, { host: wan }), true)
  s.enabled = true
  assert.equal(s.firewall(Buffer.alloc(32)), true)
  assert.deepEqual(s.logs, [])
  assert.equal(s.accept(key, payload, { host: wan }), true)
  assert.equal(s.accept(key, {}, { host: '198.51.100.7' }), true)
  s.enabled = false
  assert.equal(s.accept(key, payload, { host: wan }), true)
  assert.deepEqual(s.logs, [
    'Direct: handshake accepted public=same candidates=lan+cgnat',
    'Direct: handshake accepted public=different candidates=neither'
  ])
})

test('stream and forward stages cannot include addresses, credentials or content', async () => {
  const s = harness()
  s.enabled = true
  for (const [remoteHost, label] of [[lan, 'lan'], [cgnat, 'cgnat'], [wan, 'other']]) {
    const socket = Object.assign(new EventEmitter(), {
      rawStream: { remoteHost }, remotePublicKey: key, end () {}, destroy () {}
    })
    const done = s.serve(socket)
    socket.emit('data', frame(Buffer.concat([Buffer.from([1]), Buffer.from(code)])))
    await done
    socket.emit('close')
    assert.deepEqual(s.logs.splice(0), [
      'Direct: stream open route=' + label, 'Direct: request validated', 'Direct: response queued'
    ])
  }
})
