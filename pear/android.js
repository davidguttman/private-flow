// One framed request per worklet. No payload, keys or exception details go to logcat.
const ipc = Bare.IPC
const chunks = []
let size = 0
let replied = false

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
ipc.on('data', chunk => {
  size += chunk.length
  if (size <= 16 * 1024 * 1024 + 4) chunks.push(chunk)
})
ipc.on('end', async () => {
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
