import { randomBytes } from 'node:crypto'
import assert from 'node:assert/strict'
import { idFor } from '../functions/protocol.js'

const base = process.env.SNIPPET_TEST_URL || 'http://127.0.0.1:5075'
const owner = randomBytes(32).toString('base64url')
const id = idFor(owner)
const key = randomBytes(32).toString('base64url')
const otherKey = randomBytes(32).toString('base64url')
const validSdp = 'v=0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\na=sctp-port:5000\r\n'
const candidate = {
  candidate: 'candidate:123 1 udp 2122260223 192.0.2.1 40500 typ host generation 0',
  sdpMid: '0',
  sdpMLineIndex: 0,
}

async function call(action, body, status = 200) {
  const response = await fetch(base + '/api/' + action, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
  })
  const value = await response.json()
  assert.equal(response.status, status, action + ': ' + JSON.stringify(value))
  return value
}
try {
  await call('create', { text: 'Old payload API is disabled.' }, 410)
  await call('directStart', { id, owner, offer: validSdp, lifetime: 15, text: 'Never stored' }, 400)
  await call('directStart', { id, owner, offer: validSdp + 'a=candidate:1 1 udp 0 192.0.2.1 1 typ relay\r\n', lifetime: 15 }, 400)
  const room = await call('directStart', { id, owner, offer: validSdp, lifetime: 15 })
  assert.match(room.code, /^\d{4}$/)
  assert.ok(room.codeExpiresAt < room.expiresAt)
  const joined = await call('directJoin', { code: room.code, key })
  assert.equal(joined.offer, validSdp)
  assert.ok(!JSON.stringify(joined).includes('text'))
  await call('directJoin', { code: room.code, key: otherKey }, 409)
  await call('directExchange', { id, key: otherKey, side: 'receiver', seen: 0 }, 404)
  await call('directExchange', { id, key, side: 'receiver', seen: 0, answer: validSdp, candidates: [candidate] })
  await call('directExchange', { id, key, side: 'receiver', seen: 0, candidates: [candidate] })
  const exchanged = await call('directExchange', { id, key: owner, side: 'sender', seen: 0 })
  assert.deepEqual(exchanged, { answer: validSdp, candidates: [candidate], seen: 1 })
  const next = await call('directExchange', { id, key: owner, side: 'sender', seen: 1 })
  assert.deepEqual(next.candidates, [])
  await call('directClose', { id, owner: otherKey }, 404)
  await call('directClose', { id, owner })
  await call('directJoin', { code: room.code, key }, 404)
  console.log('Pairing access, single receiver, relay rejection, candidate exchange, room close, and legacy upload shutoff passed.')
} finally {
  await call('directClose', { id, owner })
}
