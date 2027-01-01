'use strict'
const fs = require('node:fs')
const fields = ['deliveredFrames', 'maxSilenceMs', 'resetRequests', 'timeouts', 'syncLosses', 'fecRecoveredBlocks']
function read(path) {
  const rows = new Map()
  for (const line of fs.readFileSync(path, 'utf8').trim().split('\n')) {
    const r = JSON.parse(line)
    const key = JSON.stringify([r.source, r.profile, r.seed, r.seconds, r.fps, r.mbps, r.sourceFrames, r.fixtureHash])
    if (!r.profile || rows.has(key) || !fields.every(f => Number.isInteger(r[f]))) throw Error('invalid or duplicate row')
    rows.set(key, r)
  }
  return rows
}
const [before, after] = process.argv.slice(2).map(read)
if (!before || !after || before.size !== after.size || [...before.keys()].some(k => !after.has(k)))
  throw Error('expected two matching result files')
for (const [key, r] of before) console.log(JSON.stringify({profile: r.profile, seed: r.seed,
  delta: Object.fromEntries(fields.map(f => [f, after.get(key)[f] - r[f]]))}))
