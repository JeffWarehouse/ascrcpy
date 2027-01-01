'use strict'
const {test} = require('node:test')
const assert = require('node:assert/strict')
const {once} = require('node:events')
const dgram = require('node:dgram')
const {start, parseSchedule, resolveProfileSpec} = require('./proxy')

test('loopback handshake and ASV1 forwarding preserve bytes', {timeout: 3000}, async t => {
  const server = dgram.createSocket('udp4')
  const app = dgram.createSocket('udp4')
  t.after(() => { server.close(); app.close() })
  server.bind(0, '127.0.0.1')
  await once(server, 'listening')
  const relay = start({host: '127.0.0.1', port: server.address().port, listen: 0})
  t.after(() => relay.close())
  await once(relay.client, 'listening')
  const packet = Buffer.alloc(1152, 7)
  packet.write('ASV1')
  server.on('message', (probe, peer) => {
    server.send(probe, peer.port, peer.address)
    server.send(packet, peer.port, peer.address)
  })
  app.send('PROBE test', relay.client.address().port, '127.0.0.1')
  assert.equal((await once(app, 'message'))[0].toString(), 'PROBE test')
  assert.deepEqual((await once(app, 'message'))[0], packet)
  assert.equal(relay.down.stats.offered, 1)
  assert.equal(relay.stats.forwarded, 1)
})

test('parseSchedule validates stages and supports bandwidth overrides and relay_3m', () => {
  const stages = parseSchedule('0:lan,20:relay@2.5,50:relay_3m,70:lan')
  assert.equal(stages.length, 4)
  assert.deepEqual(stages.map(s => s.atMs), [0, 20000, 50000, 70000])
  assert.deepEqual(stages.map(s => s.name), ['lan', 'relay@2.5', 'relay_3m', 'lan'])
  assert.equal(stages[1].options.mbps, 2.5)
  assert.equal(stages[1].options.lossPct, 10)
  assert.equal(stages[2].options.mbps, 3.1)
  assert.equal(resolveProfileSpec('relay@3').options.mbps, 3)

  assert.throws(() => parseSchedule(''))
  assert.throws(() => parseSchedule('5:lan'))
  assert.throws(() => parseSchedule('0:lan,10:relay,10:lan'))
  assert.throws(() => parseSchedule('0:lan,10:nonexistent'))
  assert.throws(() => parseSchedule('0:relay@0'))
})

test('dynamic schedule switches link impairment at runtime', {timeout: 3000}, async t => {
  const server = dgram.createSocket('udp4')
  const app = dgram.createSocket('udp4')
  t.after(() => { server.close(); app.close() })
  server.bind(0, '127.0.0.1')
  await once(server, 'listening')
  const seen = []
  let relayPeer = null
  const relay = start({
    host: '127.0.0.1',
    port: server.address().port,
    listen: 0,
    schedule: '0:lan,0.12:extreme,0.24:lan',
    onStageChange: name => seen.push(name),
  })
  t.after(() => relay.close())
  await once(relay.client, 'listening')
  const packet = Buffer.alloc(1152, 7)
  packet.write('ASV1')
  const gotHello = once(server, 'message')
  app.send('HELLO init', relay.client.address().port, '127.0.0.1')
  const [, peerInfo] = await gotHello
  relayPeer = peerInfo
  const send = () => server.send(packet, relayPeer.port, relayPeer.address)
  const wait = ms => new Promise(r => setTimeout(r, ms))
  send()
  await wait(20)
  assert.equal(relay.currentProfile, 'lan')
  await wait(140)
  send()
  await wait(20)
  assert.equal(relay.currentProfile, 'extreme')
  await wait(140)
  send()
  await wait(20)
  assert.equal(relay.currentProfile, 'lan')
  assert.deepEqual(seen, ['extreme', 'lan'])
})

test('proxy accepts new client UDP port on subsequent HELLO for hot switch', {timeout: 3000}, async t => {
  const server = dgram.createSocket('udp4')
  const app1 = dgram.createSocket('udp4')
  const app2 = dgram.createSocket('udp4')
  t.after(() => { server.close(); app1.close(); app2.close() })
  server.bind(0, '127.0.0.1')
  await once(server, 'listening')
  const relay = start({host: '127.0.0.1', port: server.address().port, listen: 0})
  t.after(() => relay.close())
  await once(relay.client, 'listening')
  server.on('message', (msg, peer) => {
    server.send('OK:' + msg.toString(), peer.port, peer.address)
  })
  app1.send('PROBE 12345678 0', relay.client.address().port, '127.0.0.1')
  assert.equal((await once(app1, 'message'))[0].toString(), 'OK:PROBE 12345678 0')
  app2.send('HELLO 22345678 00112233445566778899aabbccddeeff', relay.client.address().port, '127.0.0.1')
  assert.equal((await once(app2, 'message'))[0].toString(), 'OK:HELLO 22345678 00112233445566778899aabbccddeeff')
})
