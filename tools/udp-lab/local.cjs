'use strict'
// Dedicated child process only. Keep the production gateway and its wire format unchanged.
const cp = require('node:child_process')
const dgram = require('node:dgram')
const path = require('node:path')
const serial = 'emulator-5556'
if (cp.execFileSync('adb', ['-s', serial, 'emu', 'avd', 'name'], {encoding:'utf8'}).split(/\r?\n/)[0] !== 'LabTarget')
  throw Error('LabTarget required')
const [profile, adbPort] = process.argv.slice(2)
const schedule = process.env.LAB_SCHEDULE || null
const relay = require('./proxy').start({host:'127.0.0.1', port:41691, adbPort:Number(adbPort), profile, schedule})
const http = require('node:http')
const page = require('node:fs').readFileSync(path.join(__dirname, 'latency/target.html'))
const pageServer = http.createServer((req,res) => {
  if (new URL(req.url, 'http://127.0.0.1').pathname !== '/target.html') return res.writeHead(404).end()
  res.writeHead(200, {'Content-Type':'text/html; charset=utf-8', 'Cache-Control':'no-store'}).end(page)
}).listen(18765, '127.0.0.1')
const exec = cp.execFileSync
cp.execFileSync = (cmd, args, opts) => {
  if (args[0] === 'connect' && args[1] === serial) return ''
  if (args[0] !== '-s' || args[1] !== serial) throw Error('unexpected target')
  return exec(cmd, args, opts)
}
const create = dgram.createSocket
dgram.createSocket = (...args) => {
  const socket = create(...args)
  const bind = socket.bind.bind(socket)
  socket.bind = (port, ip, ready) => bind(port, '127.0.0.1', () => {
    ready()
    console.log('LAB_READY')
  })
  return socket
}
process.env.ADB = 'adb'
process.argv = ['node', 'gateway.js', '0.0.0.0', 'auto', '41691', serial]
const timer = setInterval(() => console.log(JSON.stringify({event:'labLink',tsMs:Date.now(),profile:relay.currentProfile,...relay.down.stats,...relay.stats})),1000)
require('../../gateway/gateway.js')
function stopLab() {
  clearInterval(timer)
  pageServer.close()
  relay.close()
}
process.once('SIGTERM', stopLab)
process.once('SIGINT', stopLab)
