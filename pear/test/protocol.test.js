const { test } = require('node:test')
const assert = require('node:assert/strict')
const { EventEmitter } = require('node:events')
const { parse, identity, peerAllowed, frame, readFrame, MAX_REQUEST } = require('../protocol')
const { createHash } = require('node:crypto')
const code = 'ab'.repeat(16)
const token = 'T'.repeat(43)
const device = createHash('sha256').update(token).digest('hex')
const live = { code, expires: Date.now()/1000 + 60 }

test('only single-use QR holders and registered device keys pass the DHT firewall', () => {
  assert.equal(peerAllowed(identity(code).publicKey, live, []), true)
  assert.equal(peerAllowed(identity(code).publicKey, null, []), false)
  assert.equal(peerAllowed(identity(code).publicKey, {code, expires: 0}, []), false)
  assert.equal(peerAllowed(identity(token).publicKey, null, [device]), true)
  assert.equal(peerAllowed(identity(token).publicKey, null, []), false)
  assert.equal(peerAllowed(identity('x'.repeat(43)).publicKey, live, [device]), false)
})
test('only the three bounded bridge operations, no headers or addresses from a peer', () => {
  assert.equal(parse(Buffer.from('\x01' + code)).path, '/pair')
  assert.equal(parse(Buffer.from('\x02' + token)).path, '/health')
  assert.equal(parse(Buffer.from('\x03' + token + 'WAV')).body.toString(), 'WAV')
  for (const invalid of ['\x01ffff','\x02' + token + 'x', '\x02' + 'a'.repeat(41) + '\r\n', '\x03' + token, '\x04' + token]) {
    assert.throws(() => parse(Buffer.from(invalid)))
  }
  assert.throws(() => parse(Buffer.alloc(MAX_REQUEST + 1)))
})
test('framing handles split reads and bounds memory before accepting a body', async () => {
  const packet = frame(Buffer.from('abc'))
  for (const size of [1, 3, 7]) {
    const s = new EventEmitter()
    const reply = readFrame(s, 3)
    for (let i = 0; i < packet.length; i += size) s.emit('data', packet.subarray(i, i + size))
    assert.equal((await reply).toString(), 'abc')
  }
  for (const data of [Buffer.from([255,255,255,255]), packet.subarray(0,5)]) {
    const s = new EventEmitter()
    const reply = readFrame(s, 3)
    s.emit('data', data)
    s.emit('close')
    await assert.rejects(reply)
  }
})
