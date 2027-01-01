'use strict'
// One isolated lab client per process. Never bind adbd or media on a LAN interface.
const dgram = require('node:dgram')
const net = require('node:net')
const {Network, profiles} = require('./replay/network')

function start({host, port = 41690, listen = 41690, profile = 'lan', seed = 42,
  adbPort, localAdb = 15555, controlDelay = 0}) {
  if (!net.isIPv4(host) || !Object.hasOwn(profiles, profile) ||
      !Number.isFinite(controlDelay) || controlDelay < 0 || controlDelay > 5000 ||
      !(listen === 0 || (Number.isInteger(listen) && listen > 0 && listen <= 65535)) ||
      ![port, localAdb, adbPort ?? 1].every(n => Number.isInteger(n) && n > 0 && n <= 65535))
    throw Error('Invalid IPv4, port, profile or ADB delay')
  const down = new Network({...profiles[profile], seed})
  const client = dgram.createSocket('udp4')
  const remote = dgram.createSocket('udp4')
  const pending = new Set()
  const connections = new Set()
  let epoch, peer, closed = false
  const stats = {forwarded: 0, overflow: 0, errors: 0}
  const onError = () => { stats.errors++ }
  const send = (socket, packet, ...args) => {
    if (!closed) socket.send(packet, ...args, err => { if (err) onError() })
  }
  client.on('message', (packet, source) => {
    if (source.address !== '127.0.0.1' || packet.length > 1200) return
    if (!peer && /^(PROBE |HELLO )/.test(packet.toString('ascii', 0, 6))) peer = source.port
    if (source.port === peer) send(remote, packet)
  })
  remote.on('message', packet => {
    if (!peer || closed) return
    // Never impair handshake, REPORT or STOP. Only ASV1 video enters the link model.
    if (packet.toString('ascii', 0, 4) !== 'ASV1') return send(client, packet, peer, '127.0.0.1')
    epoch ??= performance.now()
    const now = performance.now() - epoch
    const due = down.schedule(now, packet.length)
    if (due == null) return
    if (pending.size >= 8192) { stats.overflow++; return }
    const timer = setTimeout(() => {
      pending.delete(timer)
      send(client, packet, peer, '127.0.0.1')
      stats.forwarded++
    }, due - now)
    pending.add(timer)
  })
  remote.on('error', onError)
  remote.connect(port, host, () => { if (!closed) client.bind(listen, '127.0.0.1') })
  // Optional explicit TCP relay. Delay all client -> adbd bytes, preserving order/backpressure.
  const server = adbPort && net.createServer(local => {
    const upstream = net.connect(adbPort, host)
    const pair = [local, upstream]
    for (const socket of pair) {
      connections.add(socket)
      socket.on('error', onError)
      socket.on('close', () => {
        connections.delete(socket)
        for (const other of pair) other.destroy()
      })
    }
    upstream.pipe(local)
    if (!controlDelay) return local.pipe(upstream)
    local.on('data', chunk => {
      local.pause()
      setTimeout(() => {
        if (!upstream.destroyed) upstream.write(chunk, () => local.resume())
      }, controlDelay)
    })
  }).listen(localAdb, '127.0.0.1')
  return {client, stats, down, close() {
    closed = true
    for (const timer of pending) clearTimeout(timer)
    for (const socket of connections) socket.destroy()
    server?.close()
    client.close()
    remote.close()
  }}
}
module.exports = {start}
if (require.main === module) {
  const [host, profile, adb, delay = '0', seed = '42'] = process.argv.slice(2)
  const relay = start({host, profile, adbPort: adb ? Number(adb) : undefined,
    controlDelay: Number(delay), seed: Number(seed)})
  relay.client.on('listening', () => console.error('Lab UDP ready on 127.0.0.1:41690'))
  const timer = setInterval(() => console.log(JSON.stringify({event: 'labLink', tsMs: Date.now(),
    ...relay.down.stats, ...relay.stats})), 1000)
  const stop = () => { clearInterval(timer); relay.close() }
  process.once('SIGINT', stop)
  process.once('SIGTERM', stop)
}
