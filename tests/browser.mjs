import { chromium } from 'playwright'
import { mkdir, readFile, mkdtemp, open, rm } from 'node:fs/promises'
import { createReadStream } from 'node:fs'
import { createHash } from 'node:crypto'
import { tmpdir } from 'node:os'
import assert from 'node:assert/strict'
import { join } from 'node:path'

const origin = process.env.SNIPPET_TEST_URL || 'http://localhost:5173'
const shots = process.env.SNIPPET_SCREENSHOTS
const large = Number(process.env.SNIPPET_BENCH_MIB || 0)
const temporary = large ? await mkdtemp(join(tmpdir(), 'sendsnippet-direct-qa-')) : null
const browser = await chromium.launch({ channel: 'chrome' })

async function checksum(path) {
  const digest = createHash('sha256')
  for await (const chunk of createReadStream(path)) digest.update(chunk)
  return digest.digest('hex')
}

try {
  const sender = await browser.newContext({ viewport: { width: 1440, height: 1000 }, colorScheme: 'light' })
  const receiver = await browser.newContext({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true })
  const a = await sender.newPage()
  const b = await receiver.newPage()
  const errors = []
  const bodies = []
  for (const page of [a, b]) {
    page.on('pageerror', error => errors.push(error.message))
    page.on('request', request => {
      if (request.method() === 'POST') bodies.push(request.postData())
    })
  }
  await a.goto(origin)
  await a.getByRole('heading', { name: 'Send a transfer' }).waitFor()
  if (shots) {
    await mkdir(shots, { recursive: true })
    await a.screenshot({ path: join(shots, 'web-desktop.png'), fullPage: true })
  }

  await a.locator('#snippet').fill('Direct text transfer π')
  await a.getByRole('button', { name: 'Create transfer' }).click()
  await a.getByRole('heading', { name: 'Waiting for receiver' }).waitFor({ timeout: 20_000 })
  await a.getByAltText('QR code for this transfer').waitFor()
  await b.goto(await a.getByRole('textbox', { name: 'Transfer link' }).inputValue())
  await b.getByText('Direct text transfer π', { exact: true }).waitFor({ timeout: 55_000 })
  await a.getByRole('heading', { name: 'Transfer sent' }).waitFor({ timeout: 20_000 })
  await a.getByRole('button', { name: 'New transfer' }).click()

  const original = Buffer.from('A tiny direct attachment\n')
  const filename = large ? 'direct-large.bin' : 'direct-test.txt'
  let fixture
  if (large) {
    fixture = join(temporary, filename)
    const file = await open(fixture, 'w')
    await file.truncate(large * 1024 ** 2)
    await file.write(Buffer.from('Direct transfer benchmark'), 0, 25, 0)
    await file.close()
  }
  await a.locator('input[type=file]').setInputFiles(fixture || [
    { name: filename, mimeType: 'text/plain', buffer: original },
    { name: 'direct-empty.bin', mimeType: 'application/octet-stream', buffer: Buffer.alloc(0) },
  ])
  await a.locator('#snippet').fill('Direct file transfer ☕')
  await a.getByRole('button', { name: 'Create transfer' }).click()
  await a.getByRole('heading', { name: 'Waiting for receiver' }).waitFor({ timeout: 20_000 })
  const code = await a.locator('.share-code').textContent()
  assert.match(code, /^\d{4}$/)

  await b.goto(new URL('/receive', origin).href)
  const input = b.getByRole('textbox', { name: '4-digit code' })
  assert.equal(await input.getAttribute('inputmode'), 'numeric')
  await input.fill('ABCD')
  assert.equal(await input.inputValue(), '')
  const received = b.waitForEvent('download', { predicate: download => download.suggestedFilename() === filename,
    timeout: large ? 600_000 : 55_000 })
  const empty = large ? null : b.waitForEvent('download', {
    predicate: download => download.suggestedFilename() === 'direct-empty.bin', timeout: 55_000,
  })
  await input.fill(code.slice(0, 3))
  const start = Date.now()
  await input.press(code.at(-1))
  await b.getByText('Direct file transfer ☕', { exact: true }).waitFor({ timeout: 55_000 })
  const download = await received
  const path = await download.path()
  if (fixture) {
    const elapsed = (Date.now() - start) / 1000
    assert.equal(await checksum(path), await checksum(fixture))
    console.log(large + ' MiB over WebRTC in ' + elapsed.toFixed(2) + ' s, including pairing and browser save.')
  } else {
    assert.deepEqual(await readFile(path), original)
    assert.equal((await readFile(await (await empty).path())).length, 0)
  }
  await a.getByRole('heading', { name: 'Transfer sent' }).waitFor({ timeout: 20_000 })
  if (shots) await b.screenshot({ path: join(shots, 'web-mobile.png'), fullPage: true })
  await a.getByRole('button', { name: 'Activity' }).click()
  await a.getByText('Sent', { exact: true }).first().waitFor()
  assert.equal(await b.locator('body').evaluate(el => el.scrollWidth), 390)
  assert.deepEqual(errors, [])
  assert.ok(bodies.length)
  assert.ok(bodies.every(body => !/Direct text transfer|Direct file transfer|direct-test\.txt|direct-large\.bin|direct-empty\.bin/.test(body)))
  console.log('Direct browser text, link, numeric receive, files, local history and signaling-only HTTP requests passed.')
} finally {
  await browser.close()
  if (temporary) await rm(temporary, { recursive: true, force: true })
}
