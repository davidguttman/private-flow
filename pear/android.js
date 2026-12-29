// One request per worklet: a single frame, or a stream header followed by audio frames. No payload, keys or exception details go to logcat.
const ipc = Bare.IPC
const chunks = []
let size = 0
let replied = false
let live = null // forwards audio frames once a stream header has arrived

function finish (data) {
  if (replied) return
  replied = true
  const header = Buffer.alloc(4)
  if (data && data.length <= 1024 * 1024) {
    header.writeUInt32BE(data.length)
    ipc.write(header)
    ipc.end(data)
  } else {
    ipc.end(header) // zero-length reply = transport failure
  }
}

// Bare aborts the embedding process on unhandled errors by default.
Bare.on('uncaughtException', () => finish())
Bare.on('unhandledRejection', () => finish())
ipc.on('error', () => Bare.exit(1))
// [length=76][desktop key 32][op 4 or 5][token 43], then [length][audio]... and an empty frame.
const STREAM = 80
function startStream (head) {
  let waiting = [head.subarray(STREAM)]
  let write = chunk => waiting.push(chunk)
  live = chunk => write(chunk)
  const exchange = require('./client')
  exchange(head.subarray(4, STREAM), send => {
    for (const chunk of waiting) if (chunk.length) send(chunk)
    waiting = null
    write = send
  }).then(finish, () => finish())
}

ipc.on('data', chunk => {
  if (live) return live(chunk)
  const before = size
  size += chunk.length
  if (size <= 16 * 1024 * 1024 + 4) chunks.push(chunk)
  if (before < STREAM && size >= STREAM) {
    const head = Buffer.concat(chunks)
    if (head.readUInt32BE() === STREAM - 4 && (head[36] === 4 || head[36] === 5)) {
      chunks.length = 0
      try { startStream(head) } catch { finish() }
    }
  }
})
ipc.on('end', async () => {
  if (live) return
  if (size < 5 || size > 16 * 1024 * 1024 + 4) return finish()
  try {
    const frame = Buffer.concat(chunks)
    chunks.length = 0
    if (frame.readUInt32BE() !== size - 4) return finish()
    const exchange = require('./client')
    finish(await exchange(frame.subarray(4)))
  } catch {
    finish()
  }
})
