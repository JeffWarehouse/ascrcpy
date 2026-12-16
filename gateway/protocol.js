'use strict'
const HEADER = 52, SHARD = 1100, MAX = 2 * 1024 * 1024

// Every shard repeats frame metadata. Configuration and IDR share the same FEC protection.
function packetize(rs, token, {number, pts, width, height, config, data}) {
  const body = config ? Buffer.concat([config, data]) : data
  if (!body.length || body.length > MAX) throw Error('invalid frame length')
  const size = Math.min(body.length, SHARD)
  const count = Math.ceil(body.length / size)
  const parity = config ? 5 : 3
  const packets = []
  for (let base = 0; base < count; base += 10) {
    const k = Math.min(10, count - base)
    const shards = Buffer.alloc((k + parity) * size)
    body.copy(shards, 0, base * size, (base + k) * size)
    if (rs.encode(shards, k, parity) !== 0) throw Error('RS encoding failed')
    for (let i = 0; i < k + parity; i++) {
      const p = Buffer.alloc(HEADER + size)
      p.write('ASV1')
      token.copy(p, 4)
      // Datagram sequence at offset 20 is assigned by the pacer, not when enqueued.
      p.writeUInt32BE(number, 24)
      p.writeBigUInt64BE(pts, 28)
      p.writeUInt32BE(body.length, 36)
      p.writeUInt16BE(width, 40)
      p.writeUInt16BE(height, 42)
      p.writeUInt32BE(config?.length || 0, 44)
      p.writeUInt16BE(base, 48)
      p[50] = i
      p[51] = config ? 1 : 0
      shards.copy(p, HEADER, i * size, (i + 1) * size)
      packets.push(p)
    }
  }
  return packets
}

function isIdr(data) {
  for (let i = 3; i < data.length; i++) {
    if ((data[i] & 31) === 5 && data[i-1] === 1 && !data[i-2] && !data[i-3]) return true
  }
  return false
}

function reader(onFrame) {
  let pending = Buffer.alloc(0), codec = false, width, height, config, number = 0
  return chunk => {
    pending = Buffer.concat([pending, chunk])
    if (!codec) {
      if (pending.length < 4) return
      if (pending.readUInt32BE() !== 0x68323634) throw Error('expected h264')
      codec = true
      pending = pending.subarray(4)
    }
    while (pending.length >= 12) {
      const flags = pending[0]
      if (flags & 128) {
        width = pending.readUInt32BE(4)
        height = pending.readUInt32BE(8)
        if (!width || !height || width > 8192 || height > 8192) throw Error('bad dimensions')
        config = null
        pending = pending.subarray(12)
        continue
      }
      const n = pending.readUInt32BE(8)
      if (!n || n > MAX) throw Error('bad packet length')
      if (pending.length < n + 12) return
      const pts = pending.readBigUInt64BE() & ((1n << 61n) - 1n)
      const data = pending.subarray(12, 12 + n)
      pending = pending.subarray(12 + n)
      if (flags & 64) {
        if (n > 65536) throw Error('oversize config')
        config = Buffer.from(data)
        continue
      }
      if (!width || !config) throw Error('missing session/config')
      onFrame({number, pts, width, height, config: isIdr(data) ? config : null, data})
      number = (number + 1) >>> 0
    }
  }
}
module.exports = { packetize, reader }
