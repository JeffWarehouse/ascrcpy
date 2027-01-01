'use strict'
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const {execFileSync} = require('node:child_process')
const {Network, profiles, capture} = require('./network')
const {scenario, readCapture, replay} = require('./run')

test('serialization, queue budget and propagation are distinct', () => {
  const n = new Network({mbps: 1, delayMs: 10, jitterMs: 0, queueMs: 8})
  assert.deepEqual([0, 0, 0, 16].map(at => n.schedule(at, 1000)), [18, 26, null, 34])
  assert.equal(n.stats.queueDrops, 1)
  assert.equal(n.stats.maxWaitMs, 8)
  assert.throws(() => n.schedule(15, 1000))
  assert.throws(() => new Network({lossPct: 101}))
  assert.throws(() => new Network({outages: [[5, 4]]}))
})

test('burst and outage boundaries are half-open', () => {
  const n = new Network({...profiles.burst, outages: [[1, 2]]})
  const lost = [0, 1, 2, 9999, 10000, 10299, 10300].map(at => n.schedule(at, 100) === null)
  assert.deepEqual(lost, [false, true, false, false, true, true, false])
  assert.equal(n.stats.outageDrops, 3)
})

test('reordered delivery is sorted, seeded and reproducible', async () => {
  const args = {seconds: 1, profile: 'reorder', seed: 42}
  const a = await scenario(args)
  assert.deepEqual(await scenario(args), a)
  assert.notDeepEqual(await scenario({...args, seed: 43}), a)
  assert(a.every((p, i) => !i || p.atMs >= a[i-1].atMs))
  assert(a.some((p, i) => i && p.packet.readUInt32BE(20) < a[i-1].packet.readUInt32BE(20)))
})

test('real gateway ASV1 short-tail RS groups tolerate exactly five lost key shards', async () => {
  const packets = await scenario({profile: 'lan', fps: 1, seconds: 1, mbps: 0.1})
  assert.equal(packets.length, 22)
  const repairable = replay(packets.slice(5), profiles.lan)
  assert.equal(repairable.repairableBlocks, 1)
  assert.equal(repairable.completeKeys, 1)
  const incomplete = replay([...packets.slice(6), {...packets[6], atMs: 1000}], profiles.lan)
  assert.equal(incomplete.completeKeys, 0)
  assert.equal(incomplete.frameReadyP95Ms, null)
})

test('capture round trip redacts token without modifying the network packet', async t => {
  const dir = fs.mkdtempSync(require('node:path').join(require('node:os').tmpdir(), 'udp-replay-'))
  const file = dir + '/media.jsonl'
  t.after(() => fs.rmSync(dir, {recursive: true}))
  const packets = await scenario({profile: 'lan', seconds: 1})
  packets[0].packet.fill(7, 4, 20)
  const lines = packets.map(p => JSON.stringify(capture(p.atMs, p.packet)))
  assert.equal(packets[0].packet[4], 7)
  fs.writeFileSync(file, lines.join('\n'))
  const result = replay(readCapture(file), profiles.lan)
  assert.equal(result.frames, 30)
  assert.equal(result.completeFrames, 30)
  fs.writeFileSync(file, JSON.stringify({atMs: 0, packet: packets[0].packet.toString('base64')}))
  assert.throws(() => [...readCapture(file)], /redacted/)
})

test('CLI matrix is deterministic and exposes queue and loss counters', () => {
  const run = () => execFileSync(process.execPath, [require.resolve('./run'), '--profile', 'all', '--seed', '42'], {encoding: 'utf8'})
  const lines = run()
  assert.equal(lines, run())
  const results = lines.trim().split('\n').map(line => JSON.parse(line))
  assert.equal(results.length, Object.keys(profiles).length)
  for (const r of results) {
    assert.equal(r.offered, r.scheduled + r.dropped)
    assert.equal(r.dropped, r.queueDrops + r.outageDrops + r.randomDrops)
  }
  assert.equal(results.find(r => r.profile === 'outage').completeFrames, 390)
  assert.equal(results.find(r => r.profile === 'lan').completeFrames, 450)
})
