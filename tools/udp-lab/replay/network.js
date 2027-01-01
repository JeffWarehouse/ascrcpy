'use strict'

// delayMs is one way. Each direction needs its own clock-relative link.
const link = (mbps, delayMs, jitterMs, lossPct) => ({mbps, delayMs, jitterMs, lossPct})
const profiles = {
  lan: link(100, 2.5, 1, 0),
  wifi: link(30, 10, 5, 0.1),
  wan: link(12, 25, 15, 1),
  cellular: link(8, 40, 30, 3),
  congested: link(5, 50, 40, 5),
  relay: link(4, 75, 60, 10),
  severe: link(2, 100, 80, 30),
  extreme: link(2, 100, 100, 50),
  burst: {...link(30, 10, 0, 0), burstEveryMs: 10000, burstMs: 300},
  outage: {...link(30, 10, 0, 0), outages: [[3000, 5000]]},
  reorder: {...link(30, 10, 0, 0), reorderPct: 10, reorderMs: 40}
}

function capture(atMs, buffer) {
  if (buffer.length < 53 || buffer.length > 1152 || buffer.readUInt32BE() !== 0x41535631) {
    throw Error('expected ASV1 media packet')
  }
  const packet = Buffer.from(buffer)
  packet.fill(0, 4, 20)
  return {atMs, packet: packet.toString('base64')}
}

class Network {
  constructor(options = {}) {
    const defaults = {...profiles.lan, seed: 1, queueMs: 120, reorderPct: 0, reorderMs: 0,
      burstEveryMs: 0, burstMs: 0, outages: []}
    const o = this.options = {...defaults, ...options}
    for (const [name, value] of Object.entries(o)) {
      if (name === 'outages') continue
      if (!Object.hasOwn(defaults, name) || !Number.isFinite(value) || value < 0) {
        throw Error('invalid link option: ' + name)
      }
    }
    if (o.mbps < 0.001 || o.lossPct > 100 || o.reorderPct > 100 || o.seed !== (o.seed >>> 0) ||
        o.burstMs > o.burstEveryMs || !Array.isArray(o.outages) ||
        !o.outages.every(p => Array.isArray(p) && p.length === 2 && p.every(Number.isFinite) &&
          p[0] >= 0 && p[1] > p[0])) throw Error('invalid link parameters')
    this.seed = o.seed
    this.lastMs = this.freeMs = 0
    this.stats = {offered: 0, offeredBytes: 0, scheduled: 0, scheduledBytes: 0, dropped: 0,
      queueDrops: 0, outageDrops: 0, randomDrops: 0, delayedPackets: 0, maxWaitMs: 0}
  }

  random() {
    this.seed = (Math.imul(1664525, this.seed) + 1013904223) >>> 0
    return this.seed / 4294967296
  }

  schedule(atMs, bytes) {
    if (!Number.isFinite(atMs) || atMs < this.lastMs || !Number.isInteger(bytes) || bytes < 1 || bytes > 65535) {
      throw Error('expected nondecreasing times and valid packet lengths')
    }
    this.lastMs = atMs
    const o = this.options, s = this.stats
    s.offered++
    s.offeredBytes += bytes
    // Advance all three draws even if the queue rejects this packet, for paired comparisons.
    const loss = this.random() * 100 < o.lossPct
    const reorder = this.random() * 100 < o.reorderPct
    const jitter = (this.random() * 2 - 1) * o.jitterMs
    const wait = Math.max(0, this.freeMs - atMs)
    if (wait > o.queueMs) {
      s.queueDrops++
    } else {
      s.maxWaitMs = Math.max(s.maxWaitMs, wait)
      this.freeMs = atMs + wait + bytes * 8 / (o.mbps * 1000)
      if (o.outages.some(([start, end]) => start <= atMs && atMs < end) ||
          (o.burstMs && atMs >= o.burstEveryMs && atMs % o.burstEveryMs < o.burstMs)) {
        s.outageDrops++
      } else if (loss) {
        s.randomDrops++
      } else {
        s.scheduled++
        s.scheduledBytes += bytes
        if (reorder) s.delayedPackets++
        return this.freeMs + Math.max(0, o.delayMs + jitter) + (reorder ? o.reorderMs : 0)
      }
    }
    s.dropped++
    return null
  }
}

module.exports = {Network, profiles, capture}
