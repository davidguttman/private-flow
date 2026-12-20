const PRIVATE = /^(?:10|172\.(?:1[6-9]|2\d|3[01])|192\.168)\./
const TUNNEL = /^(?:tailscale|utun|tun|tap|wg|vpn|ppp|ipsec)/i

function ipv4 (host) {
  if (typeof host !== 'string') return null
  const parts = host.split('.')
  if (parts.length !== 4) return null
  let ip = 0
  for (const part of parts) {
    if (!/^(?:0|[1-9]\d{0,2})$/.test(part) || +part > 255) return null
    ip = ip * 256 + Number(part)
  }
  return ip
}

// Peer-supplied addresses are hints, never authority to probe arbitrary hosts or ports.
module.exports = function lanTarget (localHost, interfaces, addresses) {
  const local = ipv4(localHost)
  if (local === null || !PRIVATE.test(localHost) || !Array.isArray(addresses)) return null
  if (!interfaces || typeof interfaces !== 'object' || Array.isArray(interfaces)) return null

  const own = new Set()
  let mask = null
  for (const [name, entries] of Object.entries(interfaces)) {
    if (!Array.isArray(entries)) return null
    for (const entry of entries) {
      if (typeof entry?.address !== 'string') return null
      own.add(entry.address)
      if (entry.address !== localHost) continue
      if (mask !== null || entry.internal !== false || entry.family !== 'IPv4' || TUNNEL.test(name)) return null
      mask = ipv4(entry.netmask)
      if (mask === null) return null
    }
  }
  if (mask === null) return null
  const hosts = ~mask >>> 0
  if (hosts < 3 || hosts > 65535 || (hosts & (hosts + 1)) !== 0) return null // contiguous /16…/30
  const network = (local & mask) >>> 0
  if (local === network || local === network + hosts) return null

  let target = null
  for (const address of addresses) {
    const ip = ipv4(address?.host)
    if (ip === null || !Number.isInteger(address.port) || address.port < 1 || address.port > 65535) return null
    if (ip <= network || ip >= network + hosts || own.has(address.host)) continue
    if (address.port !== 49737 || (target && target.host !== address.host)) return null
    target = { host: address.host, port: address.port }
  }
  return target
}
