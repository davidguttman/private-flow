// The first 32 bytes are pinned by the phone during QR confirmation.
// They address the desktop and are not transmitted inside the request.
const DHT = require('hyperdht')
const { parse, identity, frame, readFrame, MAX_RESPONSE } = require('./protocol')

// With `source`, more frames follow the request: source(write) is called once connected.
module.exports = async function exchange (request, source) {
  const key = request.subarray(0, 32)
  const data = request.subarray(32)
  const { secret } = parse(data)
  const dht = new DHT({ ephemeral: true })
  let socket, deadline
  try {
    socket = dht.connect(key, { keyPair: identity(secret) })
    socket.on('error', () => {}) // readFrame rejects pending reads; late close errors are harmless.
    const reply = readFrame(socket, MAX_RESPONSE)
    deadline = setTimeout(() => socket.destroy(), 20000)
    socket.once('open', () => {
      const extend = () => {
        clearTimeout(deadline)
        deadline = setTimeout(() => socket.destroy(), 120000)
      }
      extend()
      socket.write(frame(data))
      if (source) source(chunk => { extend(); socket.write(chunk) })
    })
    return await reply
  } finally {
    clearTimeout(deadline)
    if (socket) socket.destroy()
    await dht.destroy({ force: true })
  }
}
