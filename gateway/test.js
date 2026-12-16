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
