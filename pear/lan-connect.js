// HyperDHT 6.37.0 waits for the phone to initiate LAN traffic. A stateful
// desktop firewall can drop that first packet. Race a single reverse ping
// from the stream socket, without replacing discovery or Noise. Keep the
// version-specific private hook isolated here; recheck it on DHT upgrades.
module.exports = function enableLan (server, dht, selectTarget, trace) {
  const { accept, _addHandshake: add } = server
  if (typeof add !== 'function' || typeof accept !== 'function') return

  // HyperDHT passes the same address object to accept after its firewall.
  // Never match by IP: concurrent handshakes can share a public address.
  const accepted = new WeakMap()
  let nextPing = 0
  server.accept = async function (key, payload, client) {
    const ok = await accept.call(this, key, payload, client)
    if (ok && client?.host) accepted.set(client, payload.addresses4)
    return ok
  }

  server._addHandshake = async function (key, noise, client, req, direct) {
    const hs = await add.call(this, key, noise, client, req, direct)
    const addresses = accepted.get(client)
    accepted.delete(client)
    if (addresses && direct === false && dht.host && client.host === dht.host) {
      tryLan(hs, addresses).catch(() => trace(() => 'lan ping failed'))
    }
    return hs
  }

  function pending (hs) {
    return !server.closed && !server._closing && !server.suspended &&
      hs?.lanPending === true && !hs.aborted && !hs.firewalled &&
      hs.rawStream && !hs.rawStream.destroyed && !hs.rawStream.destroying && !hs.rawStream.connected &&
      typeof hs.onsocket === 'function'
  }

  async function tryLan (hs, addresses) {
    const socket = dht.io?.serverSocket
    const host = dht.host
    if (!socket || !pending(hs) || Date.now() < nextPing) return
    const target = selectTarget(addresses)
    if (!target) return trace(() => 'lan no target')

    nextPing = Date.now() + 500
    trace(() => 'lan ping started')
    await dht.ping(target, { socket, ttl: 1, retry: false })
    trace(() => 'lan ping answered')
    if (pending(hs) && host === dht.host && socket === dht.io?.serverSocket) {
      hs.onsocket(socket, target.port, target.host)
    }
  }
}
