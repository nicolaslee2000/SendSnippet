import express from 'express'
import { isIP } from 'node:net'
import { initializeApp } from 'firebase-admin/app'
import { getAuth } from 'firebase-admin/auth'
import { getFirestore, Timestamp } from 'firebase-admin/firestore'
import { getStorage } from 'firebase-admin/storage'
import { onRequest } from 'firebase-functions/v2/https'
import { onSchedule } from 'firebase-functions/v2/scheduler'
import { error as logError, warn } from 'firebase-functions/logger'
import { ApiError, DAY, SHORT_CODE_TTL, hash } from './protocol.js'
import { directApi } from './direct.js'

const PROJECT = process.env.GCLOUD_PROJECT || 'sendsnippet'
const BUCKET = 'sendsnippet-transfer-eu'
const REGION = 'europe-west1'
const EMULATOR = process.env.FUNCTIONS_EMULATOR === 'true'
const GRACE = 20 * 60_000
const runtime = PROJECT === 'sendsnippet'
  ? { serviceAccount: 'sendsnippet-transfer@sendsnippet.iam.gserviceaccount.com' }
  : {}
const firebase = initializeApp({ projectId: PROJECT, storageBucket: BUCKET })
const db = getFirestore(firebase)
const auth = getAuth(firebase)
const bucket = getStorage(firebase).bucket()
const transfers = db.collection('ssTransfers')
const codes = db.collection('ssCodes')
const quotas = db.collection('ssQuota')
const object = (id, file) => bucket.file('sendsnippet-v2/' + id + '/' + file)
const app = express()
app.disable('x-powered-by')
app.use((req, res, next) => {
  res.set('Cache-Control', 'private, no-store')
  res.set('Referrer-Policy', 'no-referrer')
  next()
})

function quotaRefs(req, group, now, window) {
  const period = Math.floor(now / window)
  let address = req.ip
  if (group === 'short-code' && !EMULATOR) {
    // Google's edge appends the client and forwarding-rule addresses to the chain.
    const forwarded = req.get('x-forwarded-for')?.split(',')
    const client = forwarded?.at(-2)?.trim()
    if (client && isIP(client)) address = client
  }
  const ip = hash(period + ':' + (address || 'unknown')).slice(0, 32)
  return [quotas.doc(group + '-' + period + '-' + ip), quotas.doc(group + '-' + period)]
}

function charge(tx, snap, bytes, maxCount, maxBytes, expires,
  message = 'The transfer limit has been reached. Try again later.') {
  const count = (snap.get('count') ?? 0) + 1
  const total = (snap.get('bytes') ?? 0) + bytes
  if (count > maxCount || total > maxBytes) {
    throw new ApiError(429, message)
  }
  tx.set(snap.ref, { count, bytes: total, purgeAt: Timestamp.fromMillis(expires) })
}

async function limitAccess(req, group, perIp, global, bytes = 0, maxBytes = Infinity) {
  const now = Date.now()
  const window = { download: DAY, 'short-code': SHORT_CODE_TTL }[group] ?? 10 * 60_000
  const message = group === 'short-code'
    ? 'Too many code attempts. Try again in a few minutes or use the transfer link.'
    : undefined
  const expires = (Math.floor(now / window) + 1) * window + GRACE
  await db.runTransaction(async tx => {
    const [ip, all] = await tx.getAll(...quotaRefs(req, group, now, window))
    charge(tx, ip, bytes, perIp, Infinity, expires, message)
    charge(tx, all, bytes, global, maxBytes, expires, message)
  })
}

const { cleanDirect, ...operations } = directApi(db, { limitAccess, quotaRefs, charge })
const legacy = new Set(['create', 'complete', 'receive', 'ticket', 'revoke'])
app.post('/api/:operation', async (req, res) => {
  const operation = req.params.operation
  if (legacy.has(operation)) {
    throw new ApiError(410, 'SendSnippet now sends directly. Refresh the website or update the Android app.')
  }
  if (!req.is('application/json') || (req.rawBody?.length ?? Number(req.get('content-length'))) > 65_536) {
    throw new ApiError(400, 'Expected a JSON connection setup request up to 64 KiB.')
  }
  if (!Object.hasOwn(operations, operation)) throw new ApiError(404, 'Unknown request.')
  res.json(await operations[operation](req))
})

async function deleteFiles(id, data) {
  await Promise.all(data.files.map(file => object(id, file.id).delete({ ignoreNotFound: true })))
}

app.use((err, req, res, next) => {
  if (res.headersSent) return next(err)
  if (err instanceof ApiError) return res.status(err.status).json({ error: err.message })
  logError('SendSnippet request failed', { operation: req.params?.operation, code: err.code, name: err.name })
  res.status(500).json({ error: 'Could not connect to the transfer service. Try again.' })
})

export const transferApi = onRequest({ ...runtime, region: REGION, timeoutSeconds: 60, maxInstances: 8 }, app)

export const cleanTransfers = onSchedule({
  ...runtime, region: REGION, schedule: 'every 15 minutes', timeoutSeconds: 540, maxInstances: 1,
}, async () => {
  const now = Timestamp.now()
  const [expired, staleQuotas] = await Promise.all([
    transfers.where('purgeAt', '<=', now).orderBy('purgeAt').limit(350).get(),
    quotas.where('purgeAt', '<=', now).orderBy('purgeAt').limit(400).get(),
    cleanDirect(now),
  ])
  for (let start = 0; start < expired.size; start += 8) {
    await Promise.allSettled(expired.docs.slice(start, start + 8).map(async snap => {
      const data = snap.data()
      try {
        await deleteFiles(snap.id, data)
        if (data.files.length) {
          await auth.deleteUser('ss-' + snap.id).catch(err => {
            if (err.code !== 'auth/user-not-found') throw err
          })
        }
        const batch = db.batch()
        batch.delete(snap.ref, { lastUpdateTime: snap.updateTime })
        batch.delete(codes.doc(data.code))
        await batch.commit()
      } catch (err) {
        warn('Cleanup will retry this transfer.', { id: snap.id, code: err.code })
      }
    }))
  }
  if (!staleQuotas.empty) {
    const batch = db.batch()
    for (const snap of staleQuotas.docs) batch.delete(snap.ref)
    await batch.commit()
  }
})
