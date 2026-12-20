// Runs in Bare. The Python supervisor owns this process, a private state
// directory and the random, loopback-only bridge port. No HTTP proxy.
const DHT = require('hyperdht')
const fs = require('bare-fs')
const net = require('bare-net')
const os = require('bare-os')
const enableLan = require('./lan-connect')
const lanTarget = require('./lan-target')
const path = require('bare-path')
const { parse, identity, peerAllowed, frame, readFrame, MAX_REQUEST, MAX_RESPONSE } = require('./protocol')
const [state, port] = Bare.argv.slice(2)

// Opt in/out without restarting. Never log addresses, keys, content or raw errors.
function trace (label) {
  try {
    if (fs.existsSync(path.join(state, 'trace-connections'))) console.error('Direct: ' + label())
  } catch {} // Diagnostics must not change whether a connection succeeds.
}

function network (host) {
  if (/^(10|192\.168|172\.(1[6-9]|2\d|3[01]))\./.test(host)) return 'lan'
  if (/^100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\./.test(host)) return 'cgnat'
  return 'other'
}

function handshakeLabel (host, client, addresses = []) {
  const match = !host || !client ? 'unknown' : host === client ? 'same' : 'different'
  const types = addresses.map(addr => network(addr.host))
  const candidates = ['lan', 'cgnat'].filter(type => types.includes(type)).join('+') || 'neither'
  return 'handshake accepted public=' + match + ' candidates=' + candidates
}

function load (name, missing) {
  try {
    return JSON.parse(fs.readFileSync(path.join(state, name), 'utf8'))
  } catch (err) {
    if (err.code === 'ENOENT') return missing
    throw err
  }
}

function allowed (key) {
  try {
    return peerAllowed(key, load('pairing.json', null), load('devices.json', []))
  } catch {
    return false
  }
}

async function forward ({ path, secret, body }) {
  const socket = net.createConnection(Number(port), '127.0.0.1')
  const deadline = setTimeout(() => socket.destroy(), 118000)
  try {
    const headers = [
      (body ? 'POST' : 'GET') + ' ' + path + ' HTTP/1.0',
      'Host: 127.0.0.1',
      'Connection: close'
    ]
    if (path !== '/pair') headers.push('Authorization: Bearer ' + secret)
    if (body) {
      headers.push('Content-Type: ' + (path === '/pair' ? 'application/json' : 'audio/wav'))
      headers.push('Content-Length: ' + body.length)
    }
    socket.write(Buffer.from(headers.join('\r\n') + '\r\n\r\n'))
    if (body) socket.write(body)
    // The bridge always closes after one length-delimited JSON response.
    const chunks = []
    let bytes = 0
    for await (const chunk of socket) {
      bytes += chunk.length
      if (bytes > MAX_RESPONSE) throw new Error('Response too long')
      chunks.push(chunk)
    }
    const response = Buffer.concat(chunks)
    const split = response.indexOf('\r\n\r\n')
    const header = response.subarray(0, split).toString()
    const status = /^HTTP\/1\.[01] ([2-5]\d\d) /.exec(header)
    const length = /\r\nContent-Length: (\d+)\r?$/im.exec(header)
    if (split < 0 || !status || !length || +length[1] !== bytes - split - 4) throw new Error('Bad bridge response')
    return Buffer.concat([Buffer.from(status[1]), response.subarray(split + 4)])
  } finally {
    clearTimeout(deadline)
    socket.destroy()
  }
}

let active = 0
async function serve (socket) {
  let deadline = setTimeout(() => socket.destroy(), 20000)
  active++
  socket.on('error', () => socket.destroy())
  socket.once('close', () => {
    clearTimeout(deadline)
    active--
  })
  try {
    if (active > 4) return socket.destroy()
    trace(() => 'stream open route=' + network(socket.rawStream?.remoteHost))
    const request = parse(await readFrame(socket, MAX_REQUEST))
    clearTimeout(deadline)
    if (!identity(request.secret).publicKey.equals(socket.remotePublicKey) ||
        !allowed(socket.remotePublicKey)) return socket.destroy()
    trace(() => 'request validated')
    deadline = setTimeout(() => socket.destroy(), 120000)
    const response = await forward(request)
    if (socket.destroyed) return
    clearTimeout(deadline)
    deadline = setTimeout(() => socket.destroy(), 10000)
    socket.end(frame(response))
    trace(() => 'response queued')
  } catch {
    socket.destroy()
  }
}

async function main () {
  const seed = fs.readFileSync(path.join(state, 'seed'))
  if (seed.length !== 32 || !/^[0-9]{1,5}$/.test(port)) throw new Error('Invalid Direct host configuration')
  const dht = new DHT({ ephemeral: true })
  const server = dht.createServer({
    firewall: key => !allowed(key),
    // HyperDHT runs accept only after the firewall has authorized this peer.
    accept (key, payload, clientAddress) {
      if (active >= 4) return false
      trace(() => handshakeLabel(dht.host, clientAddress?.host, payload.addresses4))
      return true
    }
  }, serve)
  enableLan(server, dht, addresses =>
    lanTarget(dht.localAddress()?.host, os.networkInterfaces(), addresses), trace)
  const keys = DHT.keyPair(seed)
  await server.listen(keys)
  console.log(keys.publicKey.toString('hex'))
}
main().catch(() => { console.error('Direct discovery failed'); Bare.exit(1) })
