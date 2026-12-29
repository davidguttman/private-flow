const { test } = require('node:test')
const assert = require('node:assert/strict')
const { createHash } = require('node:crypto')
const { readFileSync } = require('node:fs')
const { runInNewContext } = require('node:vm')
const { PassThrough } = require('node:stream')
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
  const state = { logs, enabled: false, forwarded: [], dropped: 0, devices: '[]', reply: Promise.resolve() }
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
      write (data) { state.forwarded.push(data) },
      destroy () { state.dropped++; state.drop?.() },
      async * [Symbol.asyncIterator] () { await state.reply; yield Buffer.from('HTTP/1.0 200 OK\r\nContent-Length: 6\r\n\r\nsecret') }
    }) },
    'bare-fs': {
      existsSync: path => state.enabled && path === '/private/trace-connections',
      readFileSync: path => {
        if (path.endsWith('/seed')) return Buffer.alloc(32)
        if (path.endsWith('/pairing.json')) return JSON.stringify({ code, expires: Date.now() / 1000 + 60 })
        return state.devices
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
    const socket = Object.assign(new PassThrough(), {
      rawStream: { remoteHost }, remotePublicKey: key, end () {}, destroy () {}
    })
    const done = s.serve(socket)
    socket.write(frame(Buffer.concat([Buffer.from([1]), Buffer.from(code)])))
    await done
    socket.emit('close')
    assert.deepEqual(s.logs.splice(0), [
      'Direct: stream open route=' + label, 'Direct: request validated', 'Direct: response queued'
    ])
  }
})

test('live audio reaches the bridge as chunks, and only a completed recording is terminated', async () => {
  const token = 'T'.repeat(43)
  for (const [complete, op, type] of [[true, 4, 'application/octet-stream'], [true, 5, 'audio/x-private-flow-opus'], [false, 4, 'application/octet-stream']]) {
    const s = harness()
    s.devices = JSON.stringify([createHash('sha256').update(token).digest('hex')])
    let answer
    s.reply = new Promise((resolve, reject) => { answer = resolve; s.drop = () => reject(new Error('closed')) })
    let replied = false
    const socket = Object.assign(new PassThrough(), {
      rawStream: { remoteHost: lan }, remotePublicKey: identity(token).publicKey, end () { replied = true }
    })
    const done = s.serve(socket)
    socket.write(Buffer.concat([frame(Buffer.concat([Buffer.from([op]), Buffer.from(token)])), frame(Buffer.from('abc'))]))
    await new Promise(resolve => setTimeout(resolve, 20))
    const early = Buffer.concat(s.forwarded).toString()
    assert.match(early, /^POST \/transcribe-stream HTTP\/1\.1\r\n/)
    assert.ok(early.includes('\r\nContent-Type: ' + type + '\r\n'))
    assert.ok(early.endsWith('\r\n\r\n3\r\nabc\r\n'), 'forwarded before the recording ends')
    if (complete) {
      socket.write(Buffer.alloc(4))
      await new Promise(resolve => setTimeout(resolve, 20))
      answer()
    } else socket.destroy()
    await done
    assert.equal(Buffer.concat(s.forwarded).toString().endsWith('0\r\n\r\n'), complete)
    assert.equal(replied, complete)
    assert.ok(s.dropped > 0)
    socket.destroy()
  }
})
