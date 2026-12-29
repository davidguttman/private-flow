// One request/response per authenticated Noise stream. No user-supplied URL,
// path, header or filename crosses into the loopback HTTP client.
const DHT = require('hyperdht')
const sodium = require('sodium-universal')

const MAX_REQUEST = 44 + 16000 * 2 * 300 + 4096
const MAX_RESPONSE = 256 * 1024

// Bootstrap the phone's network identity from the one-time QR secret.
// After pairing, use the device credential. The desktop can independently
// compute its public key from the existing device hash. The actual bearer
// credential remains required for HTTP, even with the device file in hand.
function identity (secret) {
  const seed = Buffer.alloc(32)
  sodium.crypto_hash_sha256(seed, Buffer.from(secret))
  return DHT.keyPair(seed)
}

function peerAllowed (key, pairing, devices) {
  if (pairing && pairing.expires * 1000 > Date.now() && /^[0-9a-f]{32}$/.test(pairing.code) &&
      identity(pairing.code).publicKey.equals(key)) return true
  return devices.some(hash => /^[0-9a-f]{64}$/.test(hash) &&
    DHT.keyPair(Buffer.from(hash, 'hex')).publicKey.equals(key))
}

function parse (data) {
  if (data[0] === 1 && data.length === 33) {
    const code = data.subarray(1).toString()
    if (/^[0-9a-f]{32}$/.test(code)) {
      return { path: '/pair', secret: code, body: Buffer.from(JSON.stringify({ code })) }
    }
  }
  const token = data.subarray(1, 44).toString()
  if (/^[a-zA-Z0-9_-]{43}$/.test(token)) {
    if (data[0] === 2 && data.length === 44) return { path: '/health', secret: token }
    // Audio follows in further frames while the user talks; an empty frame completes the recording.
    // 4 = PCM, 5 = Opus packets, each with a 16-bit length.
    if ((data[0] === 4 || data[0] === 5) && data.length === 44) {
      return { path: '/transcribe-stream', secret: token, stream: true, opus: data[0] === 5 }
    }
    if (data[0] === 3 && data.length > 44 && data.length <= MAX_REQUEST) {
      return { path: '/transcribe', secret: token, body: data.subarray(44) }
    }
  }
  throw new Error('Invalid Direct request')
}

function frame (data) {
  const header = Buffer.alloc(4)
  header.writeUInt32BE(data.length, 0)
  return Buffer.concat([header, data])
}

function readFrame (stream, max) {
  return new Promise((resolve, reject) => {
    const header = Buffer.alloc(4)
    let offset = 0
    let body
    function cleanup () {
      stream.removeListener('close', fail)
      stream.removeListener('end', fail)
      stream.removeListener('error', fail)
      stream.removeListener('data', receive)
    }
    function fail () {
      cleanup()
      reject(new Error('Incomplete or invalid Direct frame'))
    }
    function receive (chunk) {
      if (!body) {
        const size = Math.min(4 - offset, chunk.length)
        header.set(chunk.subarray(0, size), offset)
        offset += size
        if (offset < 4) return
        const length = header.readUInt32BE(0)
        if (!length || length > max) return fail()
        body = Buffer.alloc(length)
        offset = 0
        chunk = chunk.subarray(size)
      }
      if (offset + chunk.length > body.length) return fail()
      body.set(chunk, offset)
      offset += chunk.length
      if (offset === body.length) {
        cleanup()
        resolve(body)
      }
    }
    stream.on('error', fail)
    stream.once('close', fail)
    stream.once('end', fail)
    stream.on('data', receive)
  })
}

// Reads consecutive frames. Resolves to null for an empty frame; rejects if the peer leaves.
function frames (stream) {
  const iterator = stream[Symbol.asyncIterator]()
  let chunks = []
  let size = 0
  async function take (length) {
    while (size < length) {
      const { done, value } = await iterator.next()
      if (done) throw new Error('Incomplete Direct frame')
      chunks.push(value)
      size += value.length
    }
    const all = Buffer.concat(chunks)
    chunks = [all.subarray(length)]
    size -= length
    return all.subarray(0, length)
  }
  return async max => {
    const length = (await take(4)).readUInt32BE(0)
    if (length > max) throw new Error('Invalid Direct frame')
    return length ? take(length) : null
  }
}

module.exports = { MAX_REQUEST, MAX_RESPONSE, frames, identity, peerAllowed, parse, frame, readFrame }
