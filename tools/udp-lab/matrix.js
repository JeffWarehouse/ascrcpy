'use strict'
const {spawn} = require('node:child_process')
const {once} = require('node:events')
const {createInterface} = require('node:readline')
const {scenario} = require('./replay/run')
const {profiles} = require('./replay/network')

async function main() {
  const [seed = '42', seconds = '15', fps = '30', mbps = '2'] = process.argv.slice(2)
  const options = {seed: Number(seed), seconds: Number(seconds), fps: Number(fps), mbps: Number(mbps)}
  if (![options.fps, options.seconds].every(x => Number.isInteger(x) && x >= 1 && x <= 120)
      || !(options.mbps >= 0.1 && options.mbps <= 16 && options.mbps * options.seconds <= 320))
    throw Error('invalid video parameters')
  const input = process.env.LAB_FIXTURE
  const fixtureHash = input ? require("node:crypto").createHash("sha256").update(require("node:fs").readFileSync(input)).digest("hex") : undefined
  if (input && process.argv.length > 3) throw Error('fixture has fixed video parameters')
  const child = spawn('java', ['-cp', process.env.LAB_CP, 'Receiver.java'], {stdio: ['pipe', 'pipe', 'inherit']})
  const exit = once(child, 'exit')
  const results = createInterface({input: child.stdout})[Symbol.asyncIterator]()
  const write = async data => {
    if (!child.stdin.write(data)) await once(child.stdin, 'drain')
  }
  try {
    for (const profile of Object.keys(profiles)) {
      const packets = await scenario({...options, profile, input})
      await write(Buffer.from([1]))
      const header = Buffer.alloc(6)
      for (const {packet, atMs} of packets) {
        header.writeUInt16BE(packet.length)
        header.writeInt32BE(Math.floor(atMs), 2)
        await write(Buffer.concat([header, packet]))
      }
      header.writeUInt16BE(0)
      header.writeInt32BE(1000 * options.seconds, 2)
      await write(Buffer.from(header))
      const result = JSON.parse((await results.next()).value)
      console.log(JSON.stringify({profile, fixtureHash, source: input ? 'x264-testsrc2' : 'synthetic', ...options, sourceFrames: options.fps * options.seconds, ...result}))
    }
    child.stdin.end(Buffer.from([0]))
    if ((await exit)[0] !== 0) throw Error('receiver failed')
  } finally { if (child.exitCode === null) child.kill() }
}
main().catch(error => { console.error(error); process.exitCode = 1 })
