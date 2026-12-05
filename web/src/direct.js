import { api, byteLength, limit, randomKey } from './transfer.js'

const MIB = 1024 ** 2
const WINDOW = 12 * MIB
const ACK_STEP = MIB
const TIMEOUT = 45_000
const STUN = ['stun:stun.l.google.com:19302', 'stun:stun.cloudflare.com:3478']
const INCOMPLETE = 'The direct connection ended before the transfer finished.'
const NO_ROUTE = 'Could not connect directly. Keep both devices online and try the same Wi-Fi or another network.'

function delay(ms, signal) {
  return new Promise((resolve, reject) => {
    signal.throwIfAborted()
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', stop)
      resolve()
    }, ms)
    function stop() { clearTimeout(timer); reject(signal.reason) }
    signal.addEventListener('abort', stop, { once: true })
  })
}

function timed(promise, signal, message, ms = TIMEOUT) {
  const local = new AbortController()
  return Promise.race([
    promise,
    delay(ms, AbortSignal.any([signal, local.signal])).then(() => { throw new Error(message) }),
  ]).finally(() => local.abort())
}

class Channel {
  constructor(channel, signal) {
    this.channel = channel
    this.signal = signal
    this.queue = []
    this.channel.binaryType = 'arraybuffer'
    this.channel.bufferedAmountLowThreshold = 2 * MIB
    this.open = channel.readyState === 'open' ? Promise.resolve() :
      new Promise(resolve => channel.addEventListener('open', resolve, { once: true }))
    channel.addEventListener('message', ({ data }) => {
      if (this.waiter) this.waiter(data)
      else {
        this.queue.push(data)
        if (this.queue.length > 4096) channel.close()
      }
    })
  }
  async take() {
    this.signal.throwIfAborted()
    if (this.queue.length) return this.queue.shift()
    try {
      return await timed(new Promise(resolve => { this.waiter = resolve }), this.signal, INCOMPLETE)
    } finally { this.waiter = null }
  }
  async control(expected) {
    const value = await this.take()
    if (typeof value !== 'string' || value.length > 450_000) throw new Error('Invalid transfer message.')
    const message = JSON.parse(value)
    if (expected && message.op !== expected) throw new Error('Unexpected transfer message.')
    return message
  }
  send(data) {
    this.signal.throwIfAborted()
    this.channel.send(data)
  }
  json(op, fields = {}) { this.send(JSON.stringify({ op, ...fields })) }
  async buffer() {
    if (this.channel.bufferedAmount < 4 * MIB) return
    const wake = new AbortController()
    try {
      await timed(new Promise(resolve => this.channel.addEventListener('bufferedamountlow', resolve,
        { once: true, signal: wake.signal })), this.signal, INCOMPLETE)
    } finally { wake.abort() }
  }
}

function createPeer(controller, initiator) {
  if (!globalThis.RTCPeerConnection) throw new Error('This browser does not support direct transfers.')
  const dev = ['localhost', '127.0.0.1'].includes(location.hostname)
  const pc = new RTCPeerConnection({ iceServers: dev ? [] : [{ urls: STUN }] })
  const candidates = []
  pc.addEventListener('icecandidate', ({ candidate }) => {
    if (candidate && candidate.type !== 'relay') candidates.push(candidate.toJSON())
  })
  pc.addEventListener('connectionstatechange', () => {
    if (pc.connectionState === 'failed') controller.abort(new Error(NO_ROUTE))
  })
  function wrap(channel) {
    channel.addEventListener('close', () => {
      if (!controller.signal.aborted) controller.abort(new Error(INCOMPLETE))
    })
    return new Channel(channel, controller.signal)
  }
  const pipe = initiator ? Promise.resolve(wrap(pc.createDataChannel('sendsnippet-v1'))) :
    new Promise(resolve => pc.addEventListener('datachannel', ({ channel }) => resolve(wrap(channel)), { once: true }))
  return { pc, pipe, candidates }
}

async function exchange(peer, room, key, side, lifecycle, answer, startDeadline) {
  let seen = 0, polls = 0, failures = 0
  let remoteAt = startDeadline
  const stop = new AbortController()
  const signal = AbortSignal.any([lifecycle.signal, stop.signal])
  const established = peer.pipe.then(channel => channel.open.then(() => channel))
  established.then(() => stop.abort()).catch(() => {})
  try {
    while (!signal.aborted) {
      if (Date.now() > (remoteAt ?? room.expiresAt)) {
        throw new Error(remoteAt ? NO_ROUTE : 'This pairing session expired.')
      }
      const local = peer.candidates.splice(0)
      let update
      try {
        update = await api('directExchange', {
          id: room.id, key, side, seen, candidates: local, ...(answer && { answer }),
        }, signal)
      } catch (error) {
        if (signal.aborted) throw error
        if (error.status && error.status < 500 || ++failures > 4) throw error
        peer.candidates.unshift(...local)
        await delay(700, signal)
        continue
      }
      failures = 0
      answer = null
      if (side === 'sender' && update.answer && !peer.pc.remoteDescription) {
        remoteAt = Date.now() + TIMEOUT
        await peer.pc.setRemoteDescription({ type: 'answer', sdp: update.answer })
      }
      if (peer.pc.remoteDescription) {
        for (const candidate of update.candidates) await peer.pc.addIceCandidate(candidate)
        seen = update.seen
      }
      await delay(++polls < 16 || remoteAt ? 300 : 1800, signal)
    }
  } catch (error) {
    if (!stop.signal.aborted) throw error
  }
  lifecycle.signal.throwIfAborted()
  return established
}

function manifest(text, files) {
  return { text, files: files.map(({ name, size }, id) => ({ name, size, id: String(id) })) }
}

function validateManifest(message) {
  const { text, files } = message
  if (typeof text !== 'string' || byteLength(text) > limit.text || !Array.isArray(files) || files.length > limit.files) {
    throw new Error('Unsupported transfer contents.')
  }
  let size = 0
  const checked = files.map((file, index) => {
    if (!file || file.id !== String(index) || !Number.isSafeInteger(file.size) || file.size < 0 ||
        file.size > limit.file || typeof file.name !== 'string') throw new Error('Invalid file details.')
    size += file.size
    const name = Array.from(file.name.replace(/[\u0000-\u001f\u007f-\u009f\u202a-\u202e\u2066-\u2069/\\]/g, '_').trim())
      .slice(0, 160).join('')
    return { id: file.id, size: file.size, name: name && name !== '.' && name !== '..' ? name : 'file-' + (index + 1) }
  })
  if (size > limit.total || (!text.trim() && !checked.length)) throw new Error('Unsupported transfer contents.')
  return { text, files: checked }
}

export async function sendDirect({ draft, text, files, lifetime, controller, pairing, progress, paused }) {
  const { signal } = controller
  const peer = createPeer(controller, true)
  let room
  try {
    await peer.pc.setLocalDescription(await peer.pc.createOffer())
    room = await api('directStart', { ...draft, lifetime, offer: peer.pc.localDescription.sdp }, signal)
    const transfer = { ...manifest(text, files), ...room, owner: draft.owner }
    pairing(transfer)
    const channel = await exchange(peer, room, draft.owner, 'sender', controller)
    progress(0, files.reduce((total, file) => total + file.size, 0), 'Connected')
    const encoded = new TextEncoder().encode(text)
    channel.json('manifest', { files: transfer.files, textBytes: encoded.length, version: 1 })
    for (let offset = 0; offset < encoded.length; offset += 16384) {
      channel.send(encoded.subarray(offset, offset + 16384))
    }
    await channel.control('ready')
    const chunk = Math.min(256 * 1024, peer.pc.sctp?.maxMessageSize || 65_536) || 65_536
    const total = files.reduce((sum, file) => sum + file.size, 0)
    let completed = 0
    for (const [index, file] of files.entries()) {
      channel.json('file', { index })
      await channel.control('fileReady')
      let sent = 0, acknowledged = 0, lastReport = 0
      while (sent < file.size) {
        let nextHold = 0
        while (paused()) {
          if (Date.now() >= nextHold) {
            channel.json('hold')
            nextHold = Date.now() + 10_000
          }
          await delay(200, signal)
        }
        if (sent - acknowledged >= WINDOW) acknowledged = await acknowledge(channel, acknowledged, sent)
        await channel.buffer()
        const data = await file.slice(sent, sent + chunk).arrayBuffer()
        channel.send(data)
        sent += data.byteLength
        if (Date.now() - lastReport >= 150) {
          progress(completed + acknowledged, total, file.name)
          lastReport = Date.now()
        }
      }
      for (;;) {
        const response = await channel.control()
        if (response.op === 'saved') break
        if (response.op !== 'ack') throw new Error('The receiver did not save this file.')
      }
      completed += file.size
      progress(completed, total, file.name)
    }
    channel.json('end')
    await channel.control('done')
    return transfer
  } finally {
    controller.abort()
    peer.pc.close()
    // Close also reconciles a request that reached Firebase before the browser cancelled it.
    api('directClose', { id: draft.id, owner: draft.owner }).catch(() => {})
  }
}

async function acknowledge(channel, previous, sent) {
  const { bytes } = await channel.control('ack')
  if (!Number.isSafeInteger(bytes) || bytes <= previous || bytes > sent) throw new Error('Invalid transfer acknowledgement.')
  return bytes
}

// The browser holds a disk-backed File handle, so exporting it does not load it all into memory.
let storageDirectory
async function getDirectory() {
  const root = await navigator.storage.getDirectory()
  const directory = await root.getDirectoryHandle('sendsnippet-direct', { create: true })
  try {
    for await (const name of directory.keys()) {
      const match = /^([0-9]{13})-[0-9a-f-]+$/.exec(name)
      if (match && Date.now() - Number(match[1]) > 86_400_000) await directory.removeEntry(name).catch(() => {})
    }
  } catch { /* Older browsers can still write files without this cleanup pass. */ }
  return directory
}

async function fileSink(file) {
  if (!navigator.storage?.getDirectory && file.size <= 64 * MIB) {
    const chunks = []
    return { write: block => chunks.push(block), finish: () => new Blob(chunks), abort: () => { chunks.length = 0 } }
  }
  if (!navigator.storage?.getDirectory) throw new Error('Use an up-to-date browser or Android app to save this large file.')
  storageDirectory ??= getDirectory().catch(error => { storageDirectory = null; throw error })
  const directory = await storageDirectory
  const temporary = Date.now() + '-' + crypto.randomUUID()
  const handle = await directory.getFileHandle(temporary, { create: true })
  let writer
  try { writer = await handle.createWritable() }
  catch (error) { await directory.removeEntry(temporary).catch(() => {}); throw error }
  return {
    write: block => writer.write(block),
    finish: async () => { await writer.close(); return handle.getFile() },
    abort: async () => {
      await writer.abort().catch(() => {})
      await directory.removeEntry(temporary).catch(() => {})
    },
  }
}

export async function receiveDirect({ args, controller, manifestReady, fileSaved, progress }) {
  const peer = createPeer(controller, false)
  const { signal } = controller
  let sink
  try {
    const key = randomKey(32)
    const room = await api('directJoin', { ...args, key }, signal)
    await peer.pc.setRemoteDescription({ type: 'offer', sdp: room.offer })
    await peer.pc.setLocalDescription(await peer.pc.createAnswer())
    const channel = await exchange(peer, room, key, 'receiver', controller, peer.pc.localDescription.sdp, Date.now() + TIMEOUT)
    const header = await channel.control('manifest')
    if (header.version !== 1) throw new Error('Update SendSnippet to receive this transfer.')
    if (!Number.isInteger(header.textBytes) || header.textBytes < 0 || header.textBytes > limit.text) {
      throw new Error('Invalid text size.')
    }
    const encoded = new Uint8Array(header.textBytes)
    for (let offset = 0; offset < encoded.length;) {
      const chunk = await channel.take()
      if (!(chunk instanceof ArrayBuffer) || !chunk.byteLength || chunk.byteLength > 16384 ||
          offset + chunk.byteLength > encoded.length) throw new Error('Invalid text data.')
      encoded.set(new Uint8Array(chunk), offset)
      offset += chunk.byteLength
    }
    const text = new TextDecoder('utf-8', { fatal: true }).decode(encoded)
    const transfer = { id: room.id, expiresAt: room.expiresAt, ...validateManifest({ ...header, text }) }
    manifestReady(transfer)
    channel.json('ready')
    let completed = 0
    const total = transfer.files.reduce((sum, file) => sum + file.size, 0)
    for (const [index, file] of transfer.files.entries()) {
      if ((await channel.control('file')).index !== index) throw new Error('Unexpected file in transfer.')
      sink = await fileSink(file)
      channel.json('fileReady')
      let bytes = 0, ack = 0
      while (bytes < file.size) {
        const chunk = await channel.take()
        if (typeof chunk === 'string' && JSON.parse(chunk).op === 'hold') continue
        if (!(chunk instanceof ArrayBuffer) || !chunk.byteLength || chunk.byteLength > 256 * 1024 ||
            bytes + chunk.byteLength > file.size) throw new Error('Invalid file data received.')
        await sink.write(chunk)
        bytes += chunk.byteLength
        if (bytes - ack >= ACK_STEP && bytes < file.size) {
          ack = bytes
          channel.json('ack', { bytes })
          progress(completed + bytes, total, file.name)
        }
      }
      const blob = await sink.finish()
      sink = null
      fileSaved(file, URL.createObjectURL(blob))
      completed += bytes
      progress(completed, total, file.name)
      channel.json('saved')
    }
    await channel.control('end')
    channel.json('done')
    // Give SCTP the opportunity to deliver the final acknowledgement before closing.
    await delay(400, signal).catch(() => {})
    return transfer
  } finally {
    if (sink) await sink.abort().catch(() => {})
    controller.abort()
    peer.pc.close()
  }
}
