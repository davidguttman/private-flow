// Opt-in smoke with two disposable local Bare peers. Real discovery and Noise;
// discard unsolicited LAN probes only on the test server, not in the OS.
const DHT = require('hyperdht')
const enableLan = require('../lan-connect')

async function main () {
  const desktop = new DHT({ ephemeral: true })
  const phone = new DHT({ ephemeral: true })
  const clientKey = DHT.keyPair()
  const server = desktop.createServer({
    firewall: key => !key.equals(clientKey.publicKey)
  }, stream => {
    stream.on('error', () => {})
    stream.once('data', data => stream.end(data))
  })
  let acknowledged = false
  let socket
  try {
    await phone.ready()
    const peer = phone.localAddress()
    // Both peers run on this machine, so replace the subnet guard with a
    // narrower allowlist: only the disposable client's exact local socket.
    enableLan(server, desktop, addresses =>
      addresses.find(a => a.host === peer.host && a.port === peer.port), () => {})
    await server.listen(DHT.keyPair())
    const udp = desktop.io.serverSocket
    const listeners = udp.listeners('message')
    for (const listener of listeners) udp.removeListener('message', listener)
    udp.on('message', (data, from) => {
      if (from.host === peer.host && from.port !== peer.port) return
      for (const listener of listeners) listener.call(udp, data, from)
    })
    const ping = desktop.ping.bind(desktop)
    desktop.ping = async (address, opts) => {
      const response = await ping(address, opts)
      if (address.host === peer.host && address.port === peer.port && opts?.socket === udp) {
        acknowledged = true
      }
      return response
    }
    socket = phone.connect(server.publicKey, { keyPair: clientKey })
    const result = await new Promise((resolve, reject) => {
      socket.once('error', reject)
      socket.once('close', () => reject(new Error('Closed without reply')))
      socket.once('open', () => socket.write(Buffer.from('check')))
      socket.once('data', data => resolve(data.toString()))
    })
    if (!acknowledged || result !== 'check' || socket.rawStream.remoteHost !== peer.host) {
      throw new Error('Expected desktop-initiated LAN echo')
    }
    console.log('Authenticated LAN echo passed with client probes blocked')
  } finally {
    if (socket) socket.destroy()
    await server.close()
    await Promise.all([desktop.destroy({ force: true }), phone.destroy({ force: true })])
  }
}

const deadline = setTimeout(() => Bare.exit(2), 45000)
main().then(() => clearTimeout(deadline), e => { console.error(e.message); Bare.exit(1) })
