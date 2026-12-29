const { test } = require('node:test')
const assert = require('node:assert/strict')
const { EventEmitter } = require('node:events')
const { Readable } = require('node:stream')
const { parse, identity, peerAllowed, frame, frames, readFrame, MAX_REQUEST } = require('../protocol')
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
  for (const invalid of ['\x01ffff','\x02' + token + 'x', '\x02' + 'a'.repeat(41) + '\r\n', '\x03' + token, '\x06' + token]) {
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
test('stream requests carry only a token; consecutive frames survive any split', async () => {
  const request = parse(Buffer.from('\x04' + token))
  assert.deepEqual([request.path, request.secret, request.stream], ['/transcribe-stream', token, true])
  assert.equal(request.opus, false)
  assert.equal(parse(Buffer.from('\x05' + token)).opus, true)
  assert.throws(() => parse(Buffer.from('\x04' + token + 'x')))
  const bytes = Buffer.concat([frame(Buffer.from('abc')), frame(Buffer.from('de')), Buffer.alloc(4)])
  for (const size of [1, 3, 5, 100]) {
    const parts = []
    for (let i = 0; i < bytes.length; i += size) parts.push(bytes.subarray(i, i + size))
    const next = frames(Readable.from(parts))
    assert.equal((await next(3)).toString(), 'abc')
    assert.equal((await next(3)).toString(), 'de')
    assert.equal(await next(3), null)
    await assert.rejects(next(3)) // peer left
  }
  await assert.rejects(frames(Readable.from([frame(Buffer.from('abcd'))]))(3))
})
