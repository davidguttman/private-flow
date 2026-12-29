const { test } = require('node:test')
const assert = require('node:assert/strict')
const { readFileSync } = require('node:fs')
const { EventEmitter } = require('node:events')
const { runInNewContext } = require('node:vm')

const android = readFileSync(require.resolve('../android'), 'utf8')

// Exercise the worklet boundary without a phone or any network calls.
async function exchange (chunks, client) {
  const Bare = new EventEmitter()
  const ipc = Bare.IPC = new EventEmitter()
  const sent = []
  ipc.write = part => sent.push(part)
  ipc.end = part => sent.push(part)
  runInNewContext(android, { Bare, Buffer, require: () => client })
  for (const chunk of chunks) ipc.emit('data', chunk)
  await ipc.listeners('end')[0]()
  return Buffer.concat(sent)
}

test('worklet accepts split header and binary payload, frames exactly one reply', async () => {
  const payload = Buffer.alloc(128 * 1024 + 3, 255)
  const chunks = [Buffer.from([0]), Buffer.from([2, 0, 3]), payload.subarray(0, 11), payload.subarray(11)]
  const reply = await exchange(chunks, async request => {
    assert.deepEqual(request, payload)
    return Buffer.from([0, 255])
  })
  assert.deepEqual(reply, Buffer.from([0, 0, 0, 2, 0, 255]))
})

test('truncated request never reaches the network client', async () => {
  let called = false
  const reply = await exchange([Buffer.from([0, 0, 0, 2, 1])], () => { called = true })
  assert.equal(called, false)
  assert.deepEqual(reply, Buffer.alloc(4))
})

test('worklet emits no exception text or oversized response', async () => {
  const chunks = [Buffer.from([0, 0, 0, 1, 1])]
  for (const client of [
    async () => { throw new Error('do not forward client details') },
    async () => Buffer.alloc(1024 * 1024 + 1)
  ]) {
    assert.deepEqual(await exchange(chunks, client), Buffer.alloc(4))
  }
})

test('stream header forwards audio frames as they arrive, before IPC ends', async () => {
  const Bare = new EventEmitter()
  const ipc = Bare.IPC = new EventEmitter()
  const replies = []
  ipc.write = part => replies.push(part)
  ipc.end = part => replies.push(part)
  const header = Buffer.concat([Buffer.alloc(32, 7), Buffer.from([4]), Buffer.from('T'.repeat(43))])
  const early = Buffer.from([0, 0, 0, 2, 1, 2])
  const late = Buffer.from([0, 0, 0, 1, 3, 0, 0, 0, 0])
  const sent = []
  let connect, answer
  const client = (request, source) => {
    assert.deepEqual(request, header)
    connect = () => source(chunk => sent.push(chunk))
    return new Promise(resolve => { answer = resolve })
  }
  runInNewContext(android, { Bare, Buffer, require: () => client })
  const length = Buffer.from([0, 0, 0, 76])
  ipc.emit('data', length)
  ipc.emit('data', header.subarray(0, 50))
  ipc.emit('data', Buffer.concat([header.subarray(50), early.subarray(0, 3)]))
  ipc.emit('data', early.subarray(3)) // still connecting
  connect()
  assert.deepEqual(Buffer.concat(sent), early)
  ipc.emit('data', late)
  assert.deepEqual(Buffer.concat(sent), Buffer.concat([early, late]))
  await ipc.listeners('end')[0]()
  assert.equal(replies.length, 0)
  answer(Buffer.from('200{}'))
  await new Promise(resolve => setImmediate(resolve))
  assert.deepEqual(Buffer.concat(replies), Buffer.concat([Buffer.from([0, 0, 0, 5]), Buffer.from('200{}')]))
})
