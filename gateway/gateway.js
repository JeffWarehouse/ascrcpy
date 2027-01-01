'use strict'
const {execFileSync} = require('child_process')
const net = require('net')
const {ReedSolomonErasure} = require('@subspace/reed-solomon-erasure.wasm')
const {reader, packetize} = require('./protocol')
const [bind, peer, port = '41690'] = process.argv.slice(2)
const tail = ip => net.isIPv4(ip) && /^100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\./.test(ip)
const wildcard = bind === '0.0.0.0' || bind === '*'
if (!(wildcard || tail(bind)) || !(peer === 'auto' || tail(peer)) ||
    !/^\d+$/.test(port) || +port < 1 || +port > 65535) {
  throw Error('node gateway.js <bind-IP|0.0.0.0> <phone-tail-IP|auto> [port]')
}
let peerAddr = peer === 'auto' ? null : peer   // auto = 第一次收到合法 PROBE/HELLO 的对端为准
// 第 4 个参数可指定 adb 序列号（逗号分隔多个）。不填就自动在 MuMu 的两个实例里找
const DEVICES = String(process.argv[5] || '').trim()
  ? String(process.argv[5]).split(',').map(s => s.trim()).filter(Boolean)
  : ['127.0.0.1:16384', '127.0.0.1:16416']
let device = DEVICES[0]
function adb(...args) {
  return execFileSync(process.env.ADB || 'C:\\Program Files\\Netease\\MuMu\\nx_main\\adb.exe',
    args, {timeout: 2000, encoding: 'utf8', stdio: ['ignore','pipe','pipe']}).trim()
}
// 按会话 id 找出 scrcpy 服务端到底起在哪个实例上（实例0=16384 实例1=16416）
function findDevice(sessionId) {
  for (const d of DEVICES) {
    try {
      adb('connect', d)
      if (adb('-s', d, 'get-state') !== 'device') continue
      const unix = adb('-s', d, 'shell', 'cat /proc/net/unix')
      if (unix.includes('scrcpy_' + sessionId)) return d
    } catch { /* 这个实例连不上就试下一个 */ }
  }
  return null
}

function serve(rs) {
  const udp = require('dgram').createSocket('udp4')
  let session, local, stream, openTimer, ready = false, closed = false, last = Date.now()
  let lastPacketSentAt = 0
  let seq = 0, frames = 0, keys = 0, dropped = 0, limit = 4000 // bytes/ms, 32 Mbps
  let queue = [], budget = 0, previous = performance.now()
  let idrCache = null
  // Only ASV1 sends are counted. Keep timestamps off the wire (Buffer properties).
  let sessionNo = 0, started, sampled, window, totals
  let reportBytes = 0, lastReportAt = 0, reportMaxQueueAgeMs = 0
  let sendErrorTotal = 0, reportedSendErrors = 0, lastSendErrorCode = null
  function counters() {
    return {droppedFrames: 0, idrDiscardPackets: 0, sentBytes: 0, datagrams: 0,
      nackRetransmits: 0, rsMs: 0, maxQueueAgeMs: 0, lossBps: null, reports: 0}
  }
  function queueAge(now) {
    if (!queue.length) return 0
    let oldest = queue[0].queuedAt
    for (let i = 1; i < queue.length; i++) {
      if (queue[i].queuedAt < oldest) oldest = queue[i].queuedAt
    }
    return Math.max(0, Math.floor(now - oldest))
  }
  function observeQueue(now) {
    const age = queueAge(now)
    window.maxQueueAgeMs = Math.max(window.maxQueueAgeMs, age)
    reportMaxQueueAgeMs = Math.max(reportMaxQueueAgeMs, age)
  }
  function logStats(now, summary = false) {
    observeQueue(now)
    for (const name of ['droppedFrames', 'idrDiscardPackets', 'sentBytes', 'datagrams', 'nackRetransmits', 'rsMs', 'reports']) {
      totals[name] += window[name]
    }
    totals.maxQueueAgeMs = Math.max(totals.maxQueueAgeMs, window.maxQueueAgeMs)
    if (window.reports) totals.lossBps = window.lossBps
    const stats = summary ? totals : window
    const sendErrors = summary ? sendErrorTotal : sendErrorTotal - reportedSendErrors
    if (!summary) reportedSendErrors = sendErrorTotal
    console.log(JSON.stringify({event: 'videoStats', side: 'gateway', kind: summary ? 'summary' : 'second',
      tsMs: Date.now(), sessionNo, elapsedMs: Math.round(now - (summary ? started : sampled)),
      limit, queuePackets: queue.length, oldestMs: queueAge(now), sendErrors,
      lastSendErrorCode, ...stats, rsMs: +stats.rsMs.toFixed(3)}))
    sampled = now
    window = counters()
  }
  function recordSendError(error) {
    sendErrorTotal++
    const code = error?.code || error?.errno ||
      (error?.message ? String(error.message).slice(0, 48) : 'UNKNOWN')
    lastSendErrorCode = code
    console.log(JSON.stringify({event: 'udpSendError', side: 'gateway', tsMs: Date.now(), code}))
  }
  function sendDatagram(message, port, address) {
    try {
      udp.send(message, port, address, error => {
        if (error) recordSendError(error)
      })
      return true
    } catch (error) {
      recordSendError(error)
      return false
    }
  }
  const timedRs = {
    encode(shards, k, parity) {
      const before = performance.now()
      try { return rs.encode(shards, k, parity) }
      finally { window.rsMs += performance.now() - before }
    }
  }
  function releaseLocal() {
    clearTimeout(openTimer)
    stream?.destroy()
    stream = null
    if (local) {
      try { adb('-s', device, 'forward', '--remove', 'tcp:' + local) }
      catch { console.warn('check forward', local) }
    }
    local = null
  }
  // 只结束当前会话，不关 UDP 端口 —— 端口一关，手机端立刻 ICMP Port Unreachable
  function resetSession(reason) {
    if (closed) return
    if (session) logStats(performance.now(), true)
    releaseLocal()
    session = null
    ready = false
    lastPacketSentAt = 0
    queue = []
    idrCache = null
    limit = 4000
    reportBytes = 0
    lastReportAt = 0
    reportMaxQueueAgeMs = 0
    frames = keys = dropped = 0
    sendErrorTotal = 0
    reportedSendErrors = 0
    lastSendErrorCode = null
    last = Date.now()
    console.log('session reset:', reason)
  }
  function finish(reason) {
    if (closed) return
    closed = true
    if (session) logStats(performance.now(), true)
    releaseLocal()
    udp.close()
    clearInterval(timer)
    console.log({reason, frames, keys, dropped, datagrams: seq})
  }
  const timer = setInterval(() => {
    if (Date.now() - last > (session ? 120000 : 180000)) {
      if (!session) return          // 空闲且没有会话：端口保持常开，不退出
      return resetSession('idle')
    }
    if (session && !ready && Date.now() - session.startedAt > 25000) {
      return resetSession('ready timeout')
    }
    const now = performance.now()
    if (session) {
      if (queue.length) observeQueue(now)
      if (now - sampled >= 1000) logStats(now)
    }
    budget = Math.min(16000, budget + (now - previous) * limit)
    previous = now
    while (queue.length && session && budget >= queue[0].length) {
      const packet = queue.shift()
      budget -= packet.length
      packet.writeUInt32BE(seq, 20)
      seq = (seq + 1) >>> 0
      window.sentBytes += packet.length
      reportBytes += packet.length
      window.datagrams++
      sendDatagram(packet, session.port, peerAddr)
      lastPacketSentAt = now
    }
    if (session && ready && queue.length === 0 && now - lastPacketSentAt >= 500) {
      sendDatagram('ALIVE ' + session.key, session.port, peerAddr)
      lastPacketSentAt = now
    }
  }, 2)
  const createParser = owner => reader(frame => {
    if (closed || !session || session !== owner) return
    frames++
    if (frame.config) {
      keys++
      console.log('IDR', frame.number, frame.width, frame.height, 'config bytes', frame.config.length)
      observeQueue(performance.now())
      window.idrDiscardPackets += queue.length
      queue = []
      idrCache = null
    } else if (queue.length * 1152 > Math.max(limit * 180, 120_000)) {
      window.droppedFrames++
      dropped++ // a gap in frame numbers triggers a controlled reset
      return
    }
    const packets = packetize(timedRs, session.token, frame)
    const queuedAt = performance.now()
    for (const packet of packets) packet.queuedAt = queuedAt
    if (frame.config) {
      const shards = new Map()
      for (const packet of packets) {
        shards.set(packet.readUInt16BE(48) + ':' + packet[50], {packet, count: 0})
      }
      idrCache = {number: frame.number, totalPackets: packets.length, retransmitTotal: 0, shards}
    }
    queue = queue.concat(packets)
  })
  function sendReady() {
    if (closed || !session) return
    sendDatagram('READY ' + session.key, session.port, peerAddr)
  }
  function connectVideo(owner) {
    if (closed || !session || session !== owner) return
    const parse = createParser(owner)
    const socket = stream = net.connect(+local, '127.0.0.1')
    socket.on('error', () => socket.destroy())
    socket.on('close', () => {
      if (closed || !session || session !== owner || socket !== stream) return
      if (ready) return resetSession('video closed')
      setTimeout(() => connectVideo(owner), 120)
    })
    socket.on('data', chunk => {
      if (closed || !session || session !== owner || socket !== stream) return
      if (!ready) {
        if (chunk[0] !== 0) return resetSession('bad dummy')
        ready = true
        lastPacketSentAt = performance.now()
        sendReady()
        chunk = chunk.subarray(1)
      }
      try { parse(chunk) } catch (e) { resetSession(e.message) }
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
      if (Date.now() - session.startedAt >= 25000) return resetSession('adb unavailable')
      openTimer = setTimeout(() => open(owner, attempt + 1), 500)
    }
  }
  udp.on('message', (msg, from) => {
    if (closed || msg.length > 1200) return
    const text = msg.toString('utf8')
    const probe = /^PROBE [0-7][0-9a-f]{7} \d{1,3} *$/.test(text)
    const hello = /^HELLO ([0-7][0-9a-f]{7}) ([0-9a-f]{32})$/.exec(text)
    if (from.address !== peerAddr) {
      // 没指定对端(或手机换了网络)：只接受合法的 PROBE/HELLO，认下来当对端
      if (!probe && !hello) return
      if (session && hello && (hello[1] !== session.id || hello[2] !== session.key)) return
      console.log('peer', peerAddr ? 'relocked' : 'locked', from.address)
      peerAddr = from.address
    }
    if (probe && (!session || !ready || from.port !== session.port)) return sendDatagram(msg, from.port, peerAddr)
    if (!session) {
      if (!hello) return
      session = {id: hello[1], key: hello[2], token: Buffer.from(hello[2], 'hex'), port: from.port, startedAt: Date.now()}
      sessionNo++
      started = sampled = lastReportAt = performance.now()
      reportBytes = 0
      reportMaxQueueAgeMs = 0
      totals = counters()
      window = counters()
      sendErrorTotal = 0
      reportedSendErrors = 0
      lastSendErrorCode = null
      const found = findDevice(hello[1])
      if (found) { device = found; console.log('设备', device, '(会话', hello[1] + ')') }
      else console.log('警告：两个实例都没找到 scrcpy_' + hello[1] + '，用', device)
      last = Date.now()
      open(session)
      return
    }
    if (!ready && hello && (hello[1] !== session.id || hello[2] !== session.key)) return resetSession('superseded')
    if (from.port !== session.port) return
    if (hello && hello[1] === session.id && hello[2] === session.key) {
      if (ready) sendReady()
      return
    }
    if (text === 'STOP ' + session.key) return resetSession('client stopped')
    const nack = /^NACK ([0-9a-f]{32}) (\d{1,10}) (\d{1,5}) (\d{1,2}(?:,\d{1,2}){0,14})$/.exec(text)
    if (ready && nack && nack[1] === session.key) {
      const frameNumber = +nack[2]
      const base = +nack[3]
      if (idrCache && frameNumber === idrCache.number) {
        const cap = Math.min(32, idrCache.totalPackets)
        const requested = nack[4].split(',')
        const toInsert = []
        const now = performance.now()
        for (const raw of requested) {
          if (idrCache.retransmitTotal + toInsert.length >= cap) break
          const entry = idrCache.shards.get(base + ':' + (+raw))
          if (!entry || entry.count >= 2) continue
          entry.count++
          const copy = Buffer.from(entry.packet)
          copy.queuedAt = now
          toInsert.push(copy)
        }
        if (toInsert.length) {
          idrCache.retransmitTotal += toInsert.length
          window.nackRetransmits += toInsert.length
          queue.unshift(...toInsert)
        }
      }
      return
    }
    const report = /^REPORT ([0-9a-f]{32}) (\d{1,5})$/.exec(text)
    if (ready && report && report[1] === session.key && +report[2] <= 10000) {
      last = Date.now()
      window.lossBps = +report[2]
      window.reports++
      const now = performance.now()
      observeQueue(now)
      const dtMs = Math.max(200, now - lastReportAt)
      const rateBpsMs = reportBytes / dtMs
      const activeLoad = rateBpsMs >= 500 || reportMaxQueueAgeMs >= 40
      reportBytes = 0
      reportMaxQueueAgeMs = 0
      lastReportAt = now
      const loss = +report[2] / 100
      if (loss > 15) limit = Math.max(500, Math.floor(limit * 0.6))
      else if (loss > 5 && activeLoad) limit = Math.max(500, Math.floor(limit * 0.8))
      else if (loss === 0 && limit < 4000) limit = Math.min(4000, limit + 250)
      else if (loss <= 1.5 && limit < 4000) limit = Math.min(4000, limit + 100)
      if (loss > 0) console.log('loss %', loss)
    }
  })
  udp.on('error', e => finish(e.code))
  udp.bind(+port, bind, () => console.log('listening', bind, port))
  process.on('SIGINT', () => finish('interrupt'))
  process.on('SIGTERM', () => finish('terminate'))
}
ReedSolomonErasure.fromCurrentDirectory().then(serve)
