import { createHash, randomInt, timingSafeEqual } from 'node:crypto'

export const DAY = 86_400_000
export const SHORT_CODE_TTL = 5 * 60_000

export class ApiError extends Error {
  constructor(status, message) {
    super(message)
    this.status = status
  }
}

export const hash = value => createHash('sha256').update(value).digest('hex')
export const idFor = owner => createHash('sha256').update(owner).digest().subarray(0, 24).toString('base64url')
export const validId = value => typeof value === 'string' && /^[\w-]{32}$/.test(value)
export const validOwner = value => typeof value === 'string' && /^[\w-]{43}$/.test(value)
export const normalizeCode = value => typeof value === 'string' ? value.trim() : ''
export const isShortCode = value => typeof value === 'string' && /^[0-9]{4}$/.test(value)
export const makeCode = () => String(randomInt(10_000)).padStart(4, '0')
export const ownerMatches = (value, digest) => validOwner(value) &&
  timingSafeEqual(Buffer.from(hash(value), 'hex'), Buffer.from(digest, 'hex'))
