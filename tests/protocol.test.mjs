import test from 'node:test'
import assert from 'node:assert/strict'
import { hash, idFor, isShortCode, makeCode, normalizeCode, ownerMatches, validId } from '../functions/protocol.js'

test('pairing codes use four digits and preserve leading zeros', () => {
  assert.equal(normalizeCode(' 0027 '), '0027')
  assert.equal(isShortCode('0027'), true)
  assert.equal(isShortCode('027'), false)
  assert.equal(isShortCode('1ABC'), false)
  assert.equal(isShortCode(1234), false)
  for (let index = 0; index < 50; index++) assert.match(makeCode(), /^\d{4}$/)
})

test('the public room ID and private sender credential are distinct', () => {
  const owner = 'a'.repeat(43)
  const other = 'b'.repeat(43)
  assert.equal(validId(idFor(owner)), true)
  assert.notEqual(idFor(owner), idFor(other))
  assert.equal(ownerMatches(owner, hash(owner)), true)
  assert.equal(ownerMatches(other, hash(owner)), false)
  assert.equal(ownerMatches(idFor(owner), hash(owner)), false)
})
