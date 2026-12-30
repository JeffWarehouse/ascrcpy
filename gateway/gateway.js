'use strict'
const {execFileSync} = require('child_process')
const net = require('net')
const {ReedSolomonErasure} = require('@subspace/reed-solomon-erasure.wasm')
const {reader, packetize} = require('./protocol')
const [bind, peer, port = '41690'] = process.argv.slice(2)
const tail = ip => net.isIPv4(ip) && /^100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\./.test(ip)
if (!tail(bind) || !tail(peer) || !/^\d+$/.test(port) || +port < 1 || +port > 65535) {
  throw Error('node gateway.js <local-tail-IP> <phone-tail-IP> [port]')
}
const device = '127.0.0.1:16384'
function adb(...args) {
  return execFileSync(process.env.ADB || 'C:\\Program Files\\Netease\\MuMu\\nx_main\\adb.exe',
    args, {timeout: 2000, encoding: 'utf8', stdio: ['ignore','pipe','pipe']}).trim()
}

function serve(rs) {
  const udp = require('dgram').createSocket('udp4')
  let session, local, stream, openTimer, ready = false, closed = false, last = Date.now()
  let seq = 0, frames = 0, keys = 0, dropped = 0, limit = 4000 // bytes/ms, 32 Mbps
  let queue = [], budget = 0, previous = performance.now()
  function finish(reason) {
    if (closed) return
    closed = true
    clearTimeout(openTimer)
    stream?.destroy()
    udp.close()
    clearInterval(timer)
    if (local) {
      try { adb('-s', device, 'forward', '--remove', 'tcp:' + local) }
      catch { console.warn('check forward', local) }
    }
    console.log({reason, frames, keys, dropped, datagrams: seq})
  }
  const timer = setInterval(() => {
    if (Date.now() - last > (session ? 120000 : 180000)) return finish('idle')
    const now = performance.now()
    budget = Math.min(16000, budget + (now - previous) * limit)
    previous = now
    while (queue.length && session && budget >= queue[0].length) {
      const packet = queue.shift()
      budget -= packet.length
      packet.writeUInt32BE(seq, 20)
      seq = (seq + 1) >>> 0
      udp.send(packet, session.port, peer)
    }
  }, 2)
  const createParser = owner => reader(frame => {
    if (closed || !session || session !== owner) return
    frames++
    if (frame.config) {
      keys++
      console.log('IDR', frame.number, frame.width, frame.height, 'config bytes', frame.config.length)
      queue = []
    } else if (queue.length * 1152 > limit * 180) {
      dropped++ // a gap in frame numbers triggers a controlled reset
      return
    }
    queue = queue.concat(packetize(rs, session.token, frame))
  })
  function sendReady() {
    if (closed || !session) return
    udp.send('READY ' + session.key, session.port, peer)
  }
  function connectVideo(owner) {
    if (closed || !session || session !== owner) return
    const parse = createParser(owner)
    const socket = stream = net.connect(+local, '127.0.0.1')
    socket.on('error', () => socket.destroy())
    socket.on('close', () => {
      if (closed || !session || session !== owner || socket !== stream) return
      if (ready) return finish('video closed')
      setTimeout(() => connectVideo(owner), 120)
    })
    socket.on('data', chunk => {
      if (closed || !session || session !== owner || socket !== stream) return
      if (!ready) {
        if (chunk[0] !== 0) return finish('bad dummy')
        ready = true
        sendReady()
        chunk = chunk.subarray(1)
      }
      try { parse(chunk) } catch (e) { finish(e.message) }
    })
  }
  function open(owner, attempt = 1) {
    if (closed || !session || session !== owner) return
    try {
      adb('connect', device)
      if (adb('-s', device, 'get-state') !== 'device') throw Error()
      const value = adb('-s', device, 'forward', 'tcp:0', 'localabstract:scrcpy_' + session.id)
      if (!/^\d+$/.test(value)) throw Error()
      local = value
      console.log('forward', local, 'attempt', attempt)
      connectVideo(owner)
    } catch {
      if (Date.now() - session.startedAt >= 25000) return finish('adb unavailable')
      openTimer = setTimeout(() => open(owner, attempt + 1), 500)
    }
  }
  udp.on('message', (msg, from) => {
    if (closed || peer !== from.address || msg.length > 1200) return
    const text = msg.toString('utf8')
    if (!session && /^PROBE [0-7][0-9a-f]{7} \d{1,3} *$/.test(text)) return udp.send(msg, from.port, peer)
    const hello = /^HELLO ([0-7][0-9a-f]{7}) ([0-9a-f]{32})$/.exec(text)
    if (!session) {
      if (!hello) return
      session = {id: hello[1], key: hello[2], token: Buffer.from(hello[2], 'hex'), port: from.port, startedAt: Date.now()}
      last = Date.now()
      open(session)
      return
    }
    if (!ready && hello && (hello[1] !== session.id || hello[2] !== session.key)) return finish('superseded')
    if (from.port !== session.port) return
    if (hello && hello[1] === session.id && hello[2] === session.key) {
      if (ready) sendReady()
      return
    }
    if (text === 'STOP ' + session.key) return finish('client stopped')
    const report = /^REPORT ([0-9a-f]{32}) (\d{1,5})$/.exec(text)
    if (ready && report && report[1] === session.key && +report[2] <= 10000) {
      last = Date.now()
      const loss = +report[2] / 100
      limit = loss > 8 ? 3000 : 4000
      if (loss > 0) console.log('loss %', loss)
    }
  })
  udp.on('error', e => finish(e.code))
  udp.bind(+port, bind, () => console.log('listening', bind, port))
  process.on('SIGINT', () => finish('interrupt'))
  process.on('SIGTERM', () => finish('terminate'))
}
ReedSolomonErasure.fromCurrentDirectory().then(serve)
