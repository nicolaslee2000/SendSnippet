import { Timestamp } from 'firebase-admin/firestore'
import { ApiError, DAY, SHORT_CODE_TTL, hash, idFor, isShortCode, makeCode, normalizeCode,
  ownerMatches, validId, validOwner } from './protocol.js'

const MISSING = 'This direct transfer is unavailable. Ask the sender to open a new transfer.'
const GRACE = 5 * 60_000
const MAX_CANDIDATES = 80

function exact(body, keys) {
  if (!body || Array.isArray(body) || typeof body !== 'object' ||
      Object.keys(body).some(key => !keys.includes(key))) {
    throw new ApiError(400, 'Only connection setup data is accepted.')
  }
}

function description(sdp) {
  if (typeof sdp !== 'string' || sdp.length > 16_384 || !sdp.startsWith('v=0') ||
      !sdp.includes('a=sctp-port:') ||
      sdp.split(/\r?\n/).filter(line => line.startsWith('m=')).length !== 1 ||
      !/^m=application /m.test(sdp) || /\btyp relay\b/i.test(sdp)) {
    throw new ApiError(400, 'Expected a direct WebRTC data channel.')
  }
  return sdp
}

function candidates(items = []) {
  if (!Array.isArray(items) || items.length > MAX_CANDIDATES) throw new ApiError(400, 'Too many connection candidates.')
  return items.map(item => {
    const { candidate, sdpMid, sdpMLineIndex } = item ?? {}
    if (typeof candidate !== 'string' || candidate.length > 1024 ||
        !/^candidate:.*\btyp (host|srflx|prflx)(\s|$)/i.test(candidate) || /[\r\n]/.test(candidate) ||
        (sdpMid != null && (typeof sdpMid !== 'string' || sdpMid.length > 16)) ||
        (sdpMLineIndex != null && sdpMLineIndex !== 0)) {
      throw new ApiError(400, 'Invalid direct connection candidate.')
    }
    return { candidate, sdpMid: sdpMid ?? '0', sdpMLineIndex: 0 }
  })
}

function active(snap) {
  const room = snap.data()
  if (!room || room.expiresAt <= Date.now()) throw new ApiError(404, MISSING)
  return room
}

export function directApi(db, { limitAccess, quotaRefs, charge }) {
  const rooms = db.collection('ssDirectRooms')
  const codes = db.collection('ssDirectCodes')

  async function directStart(req) {
    const body = req.body
    exact(body, ['id', 'owner', 'offer', 'lifetime'])
    const { id, owner, lifetime } = body
    if (!validOwner(owner) || idFor(owner) !== id || ![15, 60, 1440].includes(lifetime)) {
      throw new ApiError(400, 'Invalid transfer setup.')
    }
    const offer = description(body.offer)
    const ref = rooms.doc(id)
    for (let attempt = 0; attempt < 10; attempt++) {
      const now = Date.now()
      const code = makeCode()
      const reservation = codes.doc(code)
      const result = await db.runTransaction(async tx => {
        const [existing, used, ip, global] = await tx.getAll(ref, reservation, ...quotaRefs(req, 'direct-start', now, DAY))
        if (existing.exists) {
          const prior = active(existing)
          if (!ownerMatches(owner, prior.ownerHash)) throw new ApiError(404, MISSING)
          return { id, code: prior.code, expiresAt: prior.expiresAt, codeExpiresAt: prior.codeExpiresAt }
        }
        if (used.exists) return null
        const quotaExpiry = (Math.floor(now / DAY) + 1) * DAY + GRACE
        charge(tx, ip, 0, 60, Infinity, quotaExpiry)
        charge(tx, global, 0, 2000, Infinity, quotaExpiry)
        const expiresAt = now + lifetime * 60_000
        const codeExpiresAt = Math.min(now + SHORT_CODE_TTL, expiresAt)
        tx.create(ref, {
          code, ownerHash: hash(owner), receiverHash: null, offer, answer: null,
          senderCandidates: [], receiverCandidates: [], codeExpiresAt, expiresAt,
          purgeAt: Timestamp.fromMillis(expiresAt + GRACE),
        })
        tx.create(reservation, { id })
        return { id, code, expiresAt, codeExpiresAt }
      })
      if (result) return result
    }
    throw new ApiError(503, 'All nearby codes were busy. Try again.')
  }

  async function directJoin(req) {
    const body = req.body
    exact(body, ['id', 'code', 'key'])
    if (!validOwner(body.key)) throw new ApiError(400, 'Invalid receiver credentials.')
    const byCode = !validId(body.id)
    const code = normalizeCode(body.code)
    if (byCode && !isShortCode(code)) throw new ApiError(400, 'Enter a four-digit code.')
    if (byCode) await limitAccess(req, 'short-code', 8, 150)
    else await limitAccess(req, 'direct-join', 120, 12_000)
    const id = byCode ? (await codes.doc(code).get()).get('id') : body.id
    if (!validId(id)) throw new ApiError(404, MISSING)
    return db.runTransaction(async tx => {
      const ref = rooms.doc(id)
      const room = active(await tx.get(ref))
      if (byCode && (room.code !== code || room.codeExpiresAt <= Date.now())) throw new ApiError(404, MISSING)
      if (room.receiverHash && !ownerMatches(body.key, room.receiverHash)) {
        throw new ApiError(409, 'Another receiver has already joined. Ask the sender for a new code.')
      }
      if (!room.receiverHash) tx.update(ref, { receiverHash: hash(body.key) })
      return { id, expiresAt: room.expiresAt, offer: room.offer }
    })
  }

  async function directExchange(req) {
    const body = req.body
    exact(body, ['id', 'key', 'side', 'answer', 'candidates', 'seen'])
    const { id, key, side, seen } = body
    if (!validId(id) || !validOwner(key) || !['sender', 'receiver'].includes(side) ||
        !Number.isInteger(seen) || seen < 0 || seen > MAX_CANDIDATES) {
      throw new ApiError(400, 'Invalid connection setup.')
    }
    const sender = side === 'sender'
    if (sender && body.answer != null) throw new ApiError(400, 'Only the receiver submits an answer.')
    const answer = body.answer == null ? null : description(body.answer)
    const local = candidates(body.candidates)
    const ref = rooms.doc(id)
    const read = room => {
      const digest = sender ? room.ownerHash : room.receiverHash
      if (!digest || !ownerMatches(key, digest)) throw new ApiError(404, MISSING)
      const peer = sender ? room.receiverCandidates : room.senderCandidates
      return { answer: sender ? room.answer : null, candidates: peer.slice(seen), seen: peer.length }
    }
    if (!answer && local.length === 0) return read(active(await ref.get()))

    return db.runTransaction(async tx => {
      const room = active(await tx.get(ref))
      const result = read(room)
      const field = sender ? 'senderCandidates' : 'receiverCandidates'
      const updates = {}
      if (answer && !room.answer) updates.answer = answer
      if (local.length) {
        const combined = new Map([...room[field], ...local].map(candidate => [candidate.candidate, candidate]))
        if (combined.size > MAX_CANDIDATES) throw new ApiError(400, 'Too many connection candidates.')
        updates[field] = [...combined.values()]
      }
      if (Object.keys(updates).length) tx.update(ref, updates)
      return result
    })
  }

  async function directClose(req) {
    const body = req.body
    exact(body, ['id', 'owner'])
    if (!validId(body.id) || !validOwner(body.owner)) throw new ApiError(400, 'Invalid sender credentials.')
    const ref = rooms.doc(body.id)
    return db.runTransaction(async tx => {
      const room = (await tx.get(ref)).data()
      if (room && !ownerMatches(body.owner, room.ownerHash)) throw new ApiError(404, MISSING)
      if (room) {
        tx.delete(ref)
        tx.delete(codes.doc(room.code))
      }
      return { closed: true }
    })
  }

  async function cleanDirect(now) {
    const expired = await rooms.where('purgeAt', '<=', now).orderBy('purgeAt').limit(200).get()
    if (expired.empty) return
    for (let offset = 0; offset < expired.size; offset += 10) {
      await Promise.all(expired.docs.slice(offset, offset + 10).map(snap => db.runTransaction(async tx => {
        const current = await tx.get(snap.ref)
        if (!current.exists || current.get('purgeAt').toMillis() > now.toMillis()) return
        tx.delete(current.ref)
        tx.delete(codes.doc(current.get('code')))
      })))
    }
  }

  return { directStart, directJoin, directExchange, directClose, cleanDirect }
}
