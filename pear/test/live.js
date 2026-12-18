// Non-default smoke: two real Bare peers using the public HyperDHT bootstrap.
// Uses only a disposable state directory and the speech file selected by the tester.
const fs = require('bare-fs')
const exchange = require('../client')
const [, , dir, wav] = Bare.argv
const key = Buffer.from(fs.readFileSync(dir + '/key', 'utf8').trim(), 'hex')
const code = JSON.parse(fs.readFileSync(dir + '/pairing.json', 'utf8')).code

async function call (verb, secret, data = Buffer.alloc(0)) {
  const request = Buffer.concat([key, Buffer.from([verb]), Buffer.from(secret), data])
  const result = await exchange(request)
  if (result.subarray(0, 3).toString() !== '200') throw new Error('Bridge rejected request')
  return JSON.parse(result.subarray(3).toString())
}

async function main () {
  const { token } = await call(1, code)
  const result = await call(2, token)
  if (result.processing !== 'local') throw new Error('Unexpected engine')
  const speech = await call(3, token, fs.readFileSync(wav))
  if (!speech.text.trim()) throw new Error('No transcript')
  console.log('Paired, local ' + result.engine + ' transcription returned ' + speech.text.length + ' characters')
  let blocked = false
  try { await call(1, code) } catch { blocked = true }
  if (!blocked) throw new Error('Replayed a consumed QR')
  console.log('Pairing replay denied')
}

main().catch(() => { console.error('Direct smoke failed'); Bare.exit(1) })
