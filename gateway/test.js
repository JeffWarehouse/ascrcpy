'use strict'
const assert = require('assert').strict
const {reader, packetize} = require('./protocol')
const {ReedSolomonErasure} = require('@subspace/reed-solomon-erasure.wasm')
const {createHash} = require('crypto')

async function test() {
  const rs = await ReedSolomonErasure.fromCurrentDirectory()
  const token = Buffer.alloc(16, 7)
  const config = Buffer.from([0,0,1,103,0,0,1,104])
  const data = Buffer.alloc(12121)
  for (let i=0; i<data.length; i++) data[i] = (i*i+3*i+17) & 255
  data.set([0,0,1,101])
  const packet = (flags, pts, payload) => {
    const h = Buffer.alloc(12)
    h.writeBigUInt64BE(BigInt(pts), 0)
    h[0] |= flags
    h.writeUInt32BE(payload.length, 8)
    return Buffer.concat([h,payload])
  }
  const stream = Buffer.concat([Buffer.from('683236348000000000000800000003a2','hex'),
    packet(64, 0, config), packet(32, 123456, data), packet(0, 123457, Buffer.from([0,0,1,65]))])
  const frames = []
  const read = reader(f => frames.push(f))
  for (let i=0; i<stream.length; i+=19) read(stream.subarray(i,i+19))
  assert.equal(frames.length,2)
  assert.deepEqual(frames[0].config,config)
  assert.equal(frames[1].config,null)
  const key = packetize(rs,token,frames[0])
  assert.equal(key.length,15+2+5)
  assert.equal(key[15].readUInt16BE(48),10)
  assert.equal(key[0].readBigUInt64BE(28),123456n)
  const p = packetize(rs,token,frames[1])
  assert.equal(p.length,4)
  assert.equal(p[0].length,56)
  assert.throws(()=>reader(()=>{})(Buffer.alloc(4)))
  const hash = createHash('sha256')
  for (const shard of key) hash.update(shard)
  assert.equal(hash.digest('hex'),'8b61cca4db6edb9ce17b9365c48f3286806c10596b02e6d529e6eba0aa07847b')
}
test().catch(e=>{ console.error(e); process.exitCode=1 })

// Drive late callbacks without a real ADB server, network or wall-clock delays.
function testSessionReset(badChunk) {
  const {EventEmitter} = require('events')
  const udp = Object.assign(new EventEmitter(), {bind(port, ip) { assert.equal(port, 41690); assert.equal(ip, badChunk ? '100.64.0.1' : '0.0.0.0') },
    close() { assert(closing, 'reset closed the UDP listener') }})
  const sent = [], sockets = [], retries = [], sendCallbacks = []
  udp.send = (msg, port, ip, callback) => {
    assert.equal(ip, peer.address)
    assert.equal(port, peer.port)
    sent.push(msg)
    if (callback) sendCallbacks.push(callback)
  }
  const net = {...require('net'), connect() {
    const socket = Object.assign(new EventEmitter(), {destroy() {}})
    sockets.push(socket)
    return socket
  }}
  let closing = false, fail = false, device, tick, finish, now = 0
  const records = []
  const mocks = {
    net, dgram: {createSocket: () => udp},
    child_process: {execFileSync: (...args) => {
      if (fail) throw Error('offline')
      const command = args[1]
      if (command.includes('shell')) return command[1] === '127.0.0.1:16416' ? 'scrcpy_00000001' : ''
      if (command.includes('tcp:0')) device = command[1]
      return args[1].includes('get-state') ? 'device' : '12103'
    }},
    '@subspace/reed-solomon-erasure.wasm': {
      ReedSolomonErasure: {fromCurrentDirectory: () => ({then: serve => serve({encode() { now += 0.25; return 0 }})})}
    }
  }
  const peer = {address: '100.64.0.2', port: 1234}
  const source = require('fs').readFileSync(require.resolve('./gateway'), 'utf8')
  const context = {
    require: name => mocks[name] || require(name), Buffer, performance: {now: () => now},
    console: {log(line) {
      if (typeof line === 'string' && line.startsWith('{')) {
        assert(!line.includes('a'.repeat(32)))
        const event = JSON.parse(line)
        if (event.event === 'videoStats') records.push(event)
      }
    }, warn() {}},
    process: {env: {}, argv: ['node','gateway.js', ...(badChunk ? ['100.64.0.1',peer.address] : ['0.0.0.0','auto'])], on(event, fn) { if (event === 'SIGINT') finish = fn }},
    setTimeout: fn => retries.push(fn), clearTimeout() {}, setInterval(fn) { tick = fn }, clearInterval() {}
  }
  require('vm').runInNewContext(source, context)
  const stop = () => udp.emit('message', Buffer.from('STOP ' + 'a'.repeat(32)), peer)
  const hello = () => udp.emit('message', Buffer.from('HELLO 00000001 ' + 'a'.repeat(32)), peer)
  if (badChunk) {
    hello()
    sockets[0].emit('data', badChunk)
    sockets[0].emit('close')
    sockets[0].emit('data', Buffer.from([0]))
    assert.equal(retries.length, 0)
    assert.equal(sent.length, badChunk[0] === 0 ? 1 : 0)
    hello()
    assert.equal(sockets.length, 2)
    return
  }
  const probe = Buffer.from('PROBE 00000001 1')
  udp.emit('message', probe, peer)
  assert.deepEqual(sent.shift(), probe)
  fail = true
  hello()
  stop()
  fail = false
  retries.shift()()
  assert.equal(sockets.length, 0)
  hello()
  assert.equal(device, '127.0.0.1:16416')
  sockets[0].emit('close')
  stop()
  sockets[0].emit('data', Buffer.from([0]))
  hello()
  retries.shift()()
  sockets[0].emit('data', Buffer.from([0]))
  assert.equal(sockets.length, 2)
  assert.deepEqual(sent, [])
  sockets[1].emit('data', Buffer.from([0]))
  hello()
  assert.deepEqual(sent, Array(2).fill('READY ' + 'a'.repeat(32)))
  assert.deepEqual(records.map(r => r.sessionNo), [1, 2])
  // Idle/low-rate moderate loss (9.5%, empty queue, 0 B/ms) holds limit at 4000.
  udp.emit('message', Buffer.from('REPORT ' + 'a'.repeat(32) + ' 950'), peer)
  const frame = Buffer.from('00000000000000000000000400000141', 'hex')
  const idr = Buffer.from(frame)
  idr[15] = 101
  sockets[1].emit('data', Buffer.concat([
    Buffer.from('683236348000000000000800000003a240000000000000000000000400000167', 'hex'),
    ...Array(119).fill(frame)
  ]))
  now = 1000
  tick()
  const first = records[2]
  assert.equal(first.kind, 'second')
  assert.equal(first.lossBps, 950)
  assert.equal(first.limit, 4000)
  // 119 P-frames * 4 shards = 476 packets; 476 * 1152 = 548352 <= 4000 * 180 (720000), so none dropped.
  assert.equal(first.queuePackets, 476)
  assert.equal(first.oldestMs, 999)
  assert.equal(first.droppedFrames, 0)
  assert.equal(first.rsMs, 29.75)
  assert.equal(sent.filter(Buffer.isBuffer).length, 285)
  sendCallbacks.pop()(Object.assign(new Error('send failed'), {code: 'EIO'}))
  // Active load (queueAge >= 40ms observed above): 9.5% cuts 4000 -> 3200, then 3.0% deadband holds 3200.
  udp.emit('message', Buffer.from('REPORT ' + 'a'.repeat(32) + ' 950'), peer)
  udp.emit('message', Buffer.from('REPORT ' + 'a'.repeat(32) + ' 300'), peer)
  sockets[1].emit('data', idr)
  now = 2000
  tick()
  assert.equal(records[3].limit, 3200)
  assert.equal(records[3].idrDiscardPackets, 191)
  assert.equal(records[3].sentBytes, 285 * 56)
  assert.equal(records[3].lossBps, 300)
  assert.equal(records[3].droppedFrames, 0)
  assert.equal(records[3].sendErrors, 1)
  assert.equal(records[3].lastSendErrorCode, 'EIO')
  // Queue is now empty and lastPacketSentAt is 2000; ALIVE fires every 500ms without affecting stats or seq.
  now = 2499
  tick()
  assert.equal(sent.filter(m => typeof m === 'string' && m.startsWith('ALIVE ')).length, 0)
  now = 2500
  tick()
  assert.deepEqual(sent.filter(m => typeof m === 'string' && m.startsWith('ALIVE ')), ['ALIVE ' + 'a'.repeat(32)])
  now = 2999
  tick()
  assert.equal(sent.filter(m => typeof m === 'string' && m.startsWith('ALIVE ')).length, 1)
  now = 3000
  tick()
  assert.equal(sent.filter(m => typeof m === 'string' && m.startsWith('ALIVE ')).length, 2)
  assert.equal(records[4].kind, 'second')
  assert.equal(records[4].datagrams, 6)
  assert.equal(records[4].sentBytes, 6 * 60)
  assert.equal(records[4].nackRetransmits, 0)
  // Valid NACK for current IDR (frameNumber=119, base=0, totalPackets=6): max 2 per shard.
  const wrongKey = 'b'.repeat(32)
  udp.emit('message', Buffer.from('NACK ' + wrongKey + ' 119 0 0'), peer)
  udp.emit('message', Buffer.from('NACK ' + 'a'.repeat(32) + ' 118 0 0'), peer)
  udp.emit('message', Buffer.from('NACK ' + 'a'.repeat(32) + ' 119 0 0,0,0,1'), peer)
  now = 4000
  tick()
  // logStats runs before the pacer loop sends the 3 newly queued NACK packets.
  assert.equal(records[5].nackRetransmits, 3)
  assert.equal(records[5].queuePackets, 3)
  assert.equal(records[5].datagrams, 0)
  // AIMD: >15% cuts by 0.6x down to floor 500, <=1.5% recovers +100, 0% recovers +250 up to 4000.
  for (let i = 0; i < 6; i++) udp.emit('message', Buffer.from('REPORT ' + 'a'.repeat(32) + ' 2000'), peer)
  now = 5000
  tick()
  assert.equal(records[6].limit, 500)
  assert.equal(records[6].datagrams, 3)
  // Drop threshold clamps queue backlog even when limit=500 (max(500*180, 120_000)=120_000 bytes -> ~240ms).
  // 27 P-frames * 4 shards = 108 packets; 108 * 1152 = 124416 > 120000 -> 28th frame dropped.
  sockets[1].emit('data', Buffer.concat(Array(28).fill(frame)))
  assert.equal(records[6].limit, 500)
  now = 6000
  tick()
  assert.equal(records[7].droppedFrames, 1)
  // Gentle recovery (1.0% <= 1.5%): 500 -> 600, then zero-loss recovery (0%): 600 -> 850.
  udp.emit('message', Buffer.from('REPORT ' + 'a'.repeat(32) + ' 100'), peer)
  udp.emit('message', Buffer.from('REPORT ' + 'a'.repeat(32) + ' 0'), peer)
  now = 7000
  tick()
  assert.equal(records[8].limit, 850)
  // Test NACK cap per IDR frame: min(32, totalPackets). Current IDR has 6 packets, 3 already retransmitted.
  udp.emit('message', Buffer.from('NACK ' + 'a'.repeat(32) + ' 119 0 1,2,2,3,3,4,4,5,5'), peer)
  now = 8000
  tick()
  assert.equal(records[9].nackRetransmits, 3)
  stop()
  const summary = records[10]
  assert.equal(summary.kind, 'summary')
  assert.equal(summary.sessionNo, 3)
  assert.equal(summary.lossBps, 0)
  assert.equal(summary.idrDiscardPackets, 191)
  assert.equal(summary.droppedFrames, 1)
  assert.equal(summary.nackRetransmits, 6)
  assert.equal(summary.sendErrors, 1)
  assert.equal(summary.lastSendErrorCode, 'EIO')
  // Session reset restores limit back to 4000.
  hello()
  now = 9000
  tick()
  assert.equal(records[11].limit, 4000)
  closing = true
  finish('test')
  assert.equal(records[12].kind, 'summary')
  assert.equal(records[12].sessionNo, 4)
  assert.equal(records[12].datagrams, 0)
}
testSessionReset()
testSessionReset(Buffer.from([1]))
testSessionReset(Buffer.from('0068323634800000000000000000000000', 'hex'))

// Verify gentle recovery step (1.0% -> +100) and rate-based activeLoad (>= 500 B/ms with empty queue).
function testAimdRateAndGentleRecovery() {
  const {EventEmitter} = require('events')
  const udp = Object.assign(new EventEmitter(), {bind() {}, close() {}})
  const sockets = []
  udp.send = () => {}
  const net = {...require('net'), connect() {
    const socket = Object.assign(new EventEmitter(), {destroy() {}})
    sockets.push(socket)
    return socket
  }}
  let tick, now = 0
  const records = []
  const mocks = {
    net, dgram: {createSocket: () => udp},
    child_process: {execFileSync: (...args) => {
      const command = args[1]
      if (command.includes('shell')) return command[1] === '127.0.0.1:16416' ? 'scrcpy_00000001' : ''
      return command.includes('get-state') ? 'device' : '12103'
    }},
    '@subspace/reed-solomon-erasure.wasm': {
      ReedSolomonErasure: {fromCurrentDirectory: () => ({then: serve => serve({encode() { return 0 }})})}
    }
  }
  const peer = {address: '100.64.0.2', port: 1234}
  const source = require('fs').readFileSync(require.resolve('./gateway'), 'utf8')
  const context = {
    require: name => mocks[name] || require(name), Buffer, performance: {now: () => now},
    console: {log(line) {
      if (typeof line === 'string' && line.startsWith('{')) {
        const event = JSON.parse(line)
        if (event.event === 'videoStats') records.push(event)
      }
    }, warn() {}},
    process: {env: {}, argv: ['node','gateway.js','0.0.0.0','auto'], on() {}},
    setTimeout() {}, clearTimeout() {}, setInterval(fn) { tick = fn }, clearInterval() {}
  }
  require('vm').runInNewContext(source, context)
  udp.emit('message', Buffer.from('HELLO 00000001 ' + 'a'.repeat(32)), peer)
  sockets[0].emit('data', Buffer.from([0]))
  // Build a large IDR frame (>=100KB on the wire -> >500 B/ms over 200ms) that drains within 36ms.
  const payload = Buffer.alloc(80000, 0x11)
  payload.set([0,0,1,101])
  const header = Buffer.alloc(12)
  header[0] = 32
  header.writeUInt32BE(payload.length, 8)
  sockets[0].emit('data', Buffer.concat([
    Buffer.from('683236348000000000000800000003a240000000000000000000000400000167', 'hex'),
    header, payload
  ]))
  // Drain entire queue within 38ms (4000 B/ms -> 152KB) so queue is empty and reportMaxQueueAgeMs stays < 40.
  for (let t = 4; t <= 36; t += 4) {
    now = t
    tick()
  }
  // Over >=200ms min window: >100_000 / 200 >= 500 B/ms, empty queue, reportMaxQueueAgeMs < 40.
  udp.emit('message', Buffer.from('REPORT ' + 'a'.repeat(32) + ' 950'), peer)
  now = 1000
  tick()
  assert.equal(records[0].queuePackets, 0)
  assert.ok(records[0].maxQueueAgeMs < 40)
  assert.ok(records[0].sentBytes >= 100000)
  assert.equal(records[0].limit, 3200)
  // Gentle recovery: 1.0% (100 bps <= 1.5%) increments 3200 -> 3300.
  udp.emit('message', Buffer.from('REPORT ' + 'a'.repeat(32) + ' 100'), peer)
  now = 2000
  tick()
  assert.equal(records[1].limit, 3300)
  // Zero-loss recovery: 0% increments 3300 -> 3550.
  udp.emit('message', Buffer.from('REPORT ' + 'a'.repeat(32) + ' 0'), peer)
  now = 3000
  tick()
  assert.equal(records[2].limit, 3550)
}
testAimdRateAndGentleRecovery()

// Ensure PROBE is echoed even during an unready or active session (from a different port),
// and that an unready session resets after 25s without blocking subsequent connections.
function testProbeAndUnreadyTimeout() {
  const {EventEmitter} = require('events')
  const udp = Object.assign(new EventEmitter(), {bind() {}, close() {}})
  const sent = [], sockets = [], resets = []
  udp.send = (msg, port, ip) => sent.push({msg, port, ip})
  const net = {...require('net'), connect() {
    const socket = Object.assign(new EventEmitter(), {destroy() {}})
    sockets.push(socket)
    return socket
  }}
  let tick, wallMs = 1000, now = 0
  const records = []
  const mocks = {
    net, dgram: {createSocket: () => udp},
    child_process: {execFileSync: (...args) => {
      const command = args[1]
      if (command.includes('shell')) return command[1] === '127.0.0.1:16416' ? 'scrcpy_00000001' : ''
      return command.includes('get-state') ? 'device' : '12103'
    }},
    '@subspace/reed-solomon-erasure.wasm': {
      ReedSolomonErasure: {fromCurrentDirectory: () => ({then: serve => serve({encode() { return 0 }})})}
    }
  }
  const peer = {address: '100.64.0.2', port: 1234}
  const otherPort = {address: '100.64.0.2', port: 1235}
  const source = require('fs').readFileSync(require.resolve('./gateway'), 'utf8')
  const context = {
    require: name => mocks[name] || require(name), Buffer, Date: {now: () => wallMs},
    performance: {now: () => now},
    console: {log(...args) {
      const line = args[0]
      if (typeof line === 'string' && line.startsWith('{')) {
        const event = JSON.parse(line)
        if (event.event === 'videoStats') records.push(event)
      } else if (line === 'session reset:') {
        resets.push(args[1])
      }
    }, warn() {}},
    process: {env: {}, argv: ['node','gateway.js','0.0.0.0','auto'], on() {}},
    setTimeout() {}, clearTimeout() {}, setInterval(fn) { tick = fn }, clearInterval() {}
  }
  require('vm').runInNewContext(source, context)
  const probe = Buffer.from('PROBE 00000002 0'.padEnd(1168))
  // 1. Unready session (HELLO sent, dummy byte not received yet) still echoes PROBE from peer.
  udp.emit('message', Buffer.from('HELLO 00000001 ' + 'a'.repeat(32)), peer)
  udp.emit('message', probe, peer)
  assert.equal(sent.length, 1)
  assert.deepEqual(sent[0], {msg: probe, port: peer.port, ip: peer.address})
  // 2. Unready session automatically resets after 25s.
  wallMs += 25000
  tick()
  assert.equal(resets.length, 0)
  wallMs += 1
  tick()
  assert.deepEqual(resets, ['ready timeout'])
  assert.equal(records.length, 1)
  assert.equal(records[0].kind, 'summary')
  assert.equal(records[0].sessionNo, 1)
  // 3. Active ready session still echoes PROBE from another source port without resetting.
  sent.length = 0
  udp.emit('message', Buffer.from('HELLO 00000001 ' + 'b'.repeat(32)), peer)
  sockets[1].emit('data', Buffer.from([0]))
  assert.equal(sent.length, 1)
  assert.equal(sent[0].msg, 'READY ' + 'b'.repeat(32))
  udp.emit('message', probe, otherPort)
  assert.equal(sent.length, 2)
  assert.deepEqual(sent[1], {msg: probe, port: otherPort.port, ip: otherPort.address})
  assert.deepEqual(resets, ['ready timeout'])
  assert.equal(records.length, 1)
}
testProbeAndUnreadyTimeout()
