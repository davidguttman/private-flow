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
  if (typeof result.opus !== 'boolean' || result.processing !== 'local') throw new Error('Unexpected engine')
  const speech = await call(3, token, fs.readFileSync(wav))
  if (!speech.text.trim()) throw new Error('No transcript')
  // The same recording, sent in pieces as if it were still being spoken.
  const pcm = fs.readFileSync(wav).subarray(44)
  const head = Buffer.concat([key, Buffer.from([4]), Buffer.from(token)])
  const frame = data => { const h = Buffer.alloc(4); h.writeUInt32BE(data.length); return Buffer.concat([h, data]) }
  const streamed = await exchange(head, write => {
    for (let i = 0; i < pcm.length; i += 4096) write(frame(pcm.subarray(i, i + 4096)))
    write(Buffer.alloc(4))
  })
  if (JSON.parse(streamed.subarray(3).toString()).text !== speech.text) throw new Error('Streamed transcript differs')
  console.log('Streamed recording returned the same transcript')
  console.log('Paired, local ' + result.engine + ' transcription returned ' + speech.text.length + ' characters')
  let blocked = false
  try { await call(1, code) } catch { blocked = true }
  if (!blocked) throw new Error('Replayed a consumed QR')
  console.log('Pairing replay denied')
}

main().catch(() => { console.error('Direct smoke failed'); Bare.exit(1) })
