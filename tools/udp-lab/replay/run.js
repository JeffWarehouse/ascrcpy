'use strict'
const fs = require('node:fs')
const {parseArgs} = require('node:util')
const {createRequire} = require('node:module')
const gateway = createRequire(require.resolve('../../../gateway/protocol.js'))
const {packetize} = gateway('./protocol')
const {ReedSolomonErasure} = gateway('@subspace/reed-solomon-erasure.wasm')
const {Network, profiles} = require('./network')

function *synthetic(rs, seconds, fps, mbps) {
  if (!Number.isInteger(seconds) || seconds < 1 || seconds > 120 || !Number.isInteger(fps) ||
      fps < 1 || fps > 120 || !(mbps >= 0.1 && mbps <= 16) || mbps * seconds > 320) {
    throw Error('invalid synthetic video parameters or over 40 MB')
  }
  const duration = 1000 / fps
  const frameBytes = Math.floor(mbps * 125000 / fps)
  const config = Buffer.from([0, 0, 1, 103, 0, 0, 1, 104])
  let seq = 0
  for (let number = 0; number < seconds * fps; number++) {
    const key = number % fps === 0
    const data = Buffer.alloc(frameBytes, number & 255)
    data.set([0, 0, 1, key ? 101 : 65])
    const packets = packetize(rs, Buffer.alloc(16), {number, pts: BigInt(Math.round(number * duration * 1000)),
      width: 1280, height: 720, config: key ? config : null, data})
    for (const [i, packet] of packets.entries()) {
      packet.writeUInt32BE(seq++, 20)
      yield {atMs: (number + i / packets.length) * duration, packet}
    }
  }
}

function *readCapture(path) {
  const stat = fs.statSync(path)
  if (!stat.isFile() || stat.size > 64 * 1024 * 1024) throw Error('expected a JSONL file of at most 64 MiB')
  const lines = fs.readFileSync(path, 'utf8').trim().split('\n', 100001)
  if (lines.length > 100000) throw Error('too many packets')
  for (const [index, line] of lines.entries()) {
    let row
    try { row = JSON.parse(line) } catch { throw Error('invalid JSONL line ' + (index + 1)) }
    if (typeof row?.packet !== 'string' || row.packet.length > 1536) throw Error('invalid packet field')
    const packet = Buffer.from(row.packet, 'base64')
    if (packet.toString('base64') !== row.packet) throw Error('invalid base64')
    if (packet.length < 53 || packet.length > 1152 || packet.readUInt32BE() !== 0x41535631 ||
        packet.subarray(4, 20).some(Boolean)) throw Error('expected token-redacted ASV1 packet')
    yield {atMs: row.atMs, packet}
  }
}

// Determine eventual FEC recoverability. This does not model Android deadlines or reference dependencies.
function replay(source, options) {
  const net = new Network(options)
  const frames = new Map()
  for (const {packet: p, atMs} of source) {
    const number = p.readUInt32BE(24), total = p.readUInt32BE(36), cfg = p.readUInt32BE(44)
    const base = p.readUInt16BE(48), index = p[50]
    const count = Math.ceil(total / 1100), k = Math.min(10, count - base), r = cfg ? 5 : 3
    if (total > 2097152 || cfg >= total || cfg > 65536 || p[51] !== Number(cfg > 0) ||
        p.length !== 52 + Math.min(total, 1100) || base % 10 || k < 1 || index >= k + r) {
      throw Error('invalid ASV1 shard')
    }
    let frame = frames.get(number)
    if (!frame) {
      frame = {meta: p.subarray(28, 48), blocks: new Map(), start: atMs, count: Math.ceil(count / 10), key: !!cfg}
      frames.set(number, frame)
    }
    if (!frame.meta.equals(p.subarray(28, 48))) throw Error('mixed frame metadata')
    const arrival = net.schedule(atMs, p.length)
    if (arrival === null) continue
    if (!frame.blocks.has(base)) frame.blocks.set(base, {k, r, parts: []})
    frame.blocks.get(base).parts.push({arrival, index})
  }
  if (!frames.size) throw Error('no frames')
  let repairableBlocks = 0, keyFrames = 0, completeKeys = 0
  const delays = []
  for (const frame of frames.values()) {
    if (frame.key) keyFrames++
    let ready = frame.start, complete = 0
    for (const {k, r, parts} of frame.blocks.values()) {
      if (parts.length < k) continue
      const flags = Array(k + r).fill(false)
      let unique = 0
      for (const part of parts.sort((a, b) => a.arrival - b.arrival)) {
        if (flags[part.index]) continue
        flags[part.index] = true
        if (++unique !== k) continue
        if (!flags.slice(0, k).every(Boolean)) {
          repairableBlocks++
        }
        ready = Math.max(ready, part.arrival)
        complete++
        break
      }
    }
    if (complete === frame.count) {
      delays.push(ready - frame.start)
      if (frame.key) completeKeys++
    }
  }
  delays.sort((a, b) => a - b)
  const quantile = q => delays.length ? +delays[Math.ceil(q * delays.length) - 1].toFixed(3) : null
  return {link: net.options, ...net.stats, frames: frames.size, completeFrames: delays.length,
    keyFrames, completeKeys, repairableBlocks, frameReadyP50Ms: quantile(0.5), frameReadyP95Ms: quantile(0.95)}
}

async function scenario({profile = 'wifi', seed = 1, seconds = 15, fps = 30, mbps = 2, input, link = {}} = {}) {
  if (!Object.hasOwn(profiles, profile)) throw Error('unknown profile')
  const rs = await ReedSolomonErasure.fromCurrentDirectory()
  const net = new Network({...profiles[profile], ...link, seed})
  const delivered = []
  for (const {atMs, packet} of input ? readCapture(input) : synthetic(rs, seconds, fps, mbps)) {
    const due = net.schedule(atMs, packet.length)
    if (due !== null) delivered.push({atMs: due, packet})
  }
  return delivered.sort((a, b) => a.atMs - b.atMs)
}

async function main() {
  const {values: args} = parseArgs({options: Object.fromEntries(
    ['profile', 'input', 'seed', 'seconds', 'fps', 'video-mbps', 'link'].map(k => [k, {type: 'string'}]))})
  const seconds = Number(args.seconds ?? 15), fps = Number(args.fps ?? 30), mbps = Number(args['video-mbps'] ?? 2)
  const names = args.profile === 'all' ? Object.keys(profiles) : [args.profile ?? 'wifi']
  let overrides
  try { overrides = JSON.parse(args.link ?? '{}') } catch { throw Error('invalid --link JSON') }
  if (!overrides || typeof overrides !== 'object' || Array.isArray(overrides)) throw Error('expected link options')
  const rs = await ReedSolomonErasure.fromCurrentDirectory()
  for (const profile of names) {
    if (!Object.hasOwn(profiles, profile)) throw Error('unknown profile')
    const source = args.input ? readCapture(args.input) : synthetic(rs, seconds, fps, mbps)
    const result = replay(source, {...profiles[profile], ...overrides, seed: Number(args.seed ?? 1)})
    const input = args.input ? {source: 'capture'} : {source: 'synthetic', seconds, fps, videoMbps: mbps}
    console.log(JSON.stringify({profile, ...input, ...result}))
  }
}

if (require.main === module) main().catch(e => { console.error(e.message); process.exitCode = 1 })
module.exports = {scenario, synthetic, readCapture, replay}
