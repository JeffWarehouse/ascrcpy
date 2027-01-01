'use strict'
// Generate a public, local test pattern. No screen capture or remote user data.
const {execFileSync} = require('node:child_process')
const gateway = require('node:module').createRequire(require.resolve('../../gateway/protocol'))
const {packetize} = gateway('./protocol')
const {ReedSolomonErasure} = gateway('@subspace/reed-solomon-erasure.wasm')
const {capture} = require('./replay/network')

async function main() {
  const rs = await ReedSolomonErasure.fromCurrentDirectory()
  const raw = execFileSync('ffmpeg', ['-v', 'error', '-f', 'lavfi', '-i', 'testsrc2=size=960x436:rate=30',
    '-frames:v', '450', '-c:v', 'libx264', '-threads', '1', '-preset', 'veryfast', '-tune', 'zerolatency',
    '-b:v', '2M', '-x264-params', 'aud=1:keyint=30:scenecut=0:repeat-headers=1',
    '-f', 'h264', 'pipe:1'], {maxBuffer: 16000000})
  const starts = []
  for (let i = 0; i < raw.length - 3; ++i) {
    if (raw[i] === 0 && raw[i+1] === 0 && raw[i+2] === 1) {
      starts.push({offset: i && !raw[i-1] ? i-1 : i, type: raw[i+3] & 31})
      i += 2
    }
  }
  const frames = []
  for (const [i, nal] of starts.entries()) {
    if (nal.type === 9) frames.push({cfg: [], parts: [], key: false})
    const f = frames.at(-1)
    if (nal.type === 5) f.key = true
    const bucket = [7,8].includes(nal.type) ? f.cfg : f.parts
    bucket.push(raw.subarray(nal.offset, starts[i+1]?.offset ?? raw.length))
  }
  if (frames.length !== 450) throw Error('unexpected H.264 access unit count')
  let seq = 0, at = 0
  for (const [number, frame] of frames.entries()) {
    const config = frame.key ? Buffer.concat(frame.cfg) : null
    if (frame.key && !config.length) throw Error('missing codec configuration')
    const packets = packetize(rs, Buffer.alloc(16), {number, pts: BigInt(Math.round(number * 1e6 / 30)),
      width: 960, height: 436, config, data: Buffer.concat(frame.parts)})
    at = Math.max(at, number * 1000 / 30)
    for (const packet of packets) {
      packet.writeUInt32BE(seq++, 20)
      console.log(JSON.stringify(capture(at, packet)))
      at += packet.length / 4000
    }
  }
}
main().catch(e => { console.error(e.message); process.exitCode = 1 })
