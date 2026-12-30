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
    close() { assert.fail('reset closed the UDP listener') }})
  const sent = [], sockets = [], retries = []
  udp.send = (msg, port, ip) => {
    assert.equal(ip, peer.address)
    assert.equal(port, peer.port)
    sent.push(msg)
  }
  const net = {...require('net'), connect() {
    const socket = Object.assign(new EventEmitter(), {destroy() {}})
    sockets.push(socket)
    return socket
  }}
  let fail = false, device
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
      ReedSolomonErasure: {fromCurrentDirectory: () => ({then: serve => serve({})})}
    }
  }
  const peer = {address: '100.64.0.2', port: 1234}
  const source = require('fs').readFileSync(require.resolve('./gateway'), 'utf8')
  const context = {
    require: name => mocks[name] || require(name), Buffer, performance,
    process: {env: {}, argv: ['node','gateway.js', ...(badChunk ? ['100.64.0.1',peer.address] : ['0.0.0.0','auto'])], on() {}},
    setTimeout: fn => retries.push(fn), clearTimeout() {}, setInterval() {}, clearInterval() {}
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
}
testSessionReset()
testSessionReset(Buffer.from([1]))
testSessionReset(Buffer.from('0068323634800000000000000000000000', 'hex'))
