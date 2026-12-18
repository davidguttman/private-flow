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
