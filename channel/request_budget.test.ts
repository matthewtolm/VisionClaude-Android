import { test, expect, beforeEach, afterEach } from 'bun:test'
import { mkdtempSync, rmSync, writeFileSync, chmodSync, readFileSync, symlinkSync, statSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { RequestBudget, readLimits, DEFAULT_LIMITS, FileLedgerStore, parseLedger, type LedgerStore, type LedgerState } from './request_budget'

const MIN = 60_000
const HOUR = 3_600_000
const DAY = 86_400_000

class MemoryStore implements LedgerStore {
  saved: LedgerState | null = null
  failSave = false
  constructor(private initial: LedgerState | null = null, private failLoad = false) {}
  load() { if (this.failLoad) throw new Error('corrupt'); return this.initial }
  save(state: LedgerState) { if (this.failSave) throw new Error('disk full'); this.saved = state }
}

test('six requests per rolling minute', () => {
  let now = 0
  const budget = new RequestBudget(() => now)
  for (let i = 0; i < 6; i++) expect(budget.admit(false)).toBe('admitted')
  expect(budget.admit(false)).toBe('limited')
  now = MIN - 1
  expect(budget.admit(false)).toBe('limited')
  now = MIN
  expect(budget.admit(false)).toBe('admitted')
})

test('images share total budget and have a separate limit', () => {
  const budget = new RequestBudget(() => 0)
  expect(budget.admit(true)).toBe('admitted')
  expect(budget.admit(true)).toBe('admitted')
  expect(budget.admit(true)).toBe('limited')
  for (let i = 0; i < 4; i++) expect(budget.admit(false)).toBe('admitted')
  expect(budget.admit(false)).toBe('limited')
})

test('hourly and daily limits bound sustained use', () => {
  let now = 0
  const budget = new RequestBudget(() => now)
  let admitted = 0
  // One request per minute stays under the minute limit, so the hour window decides.
  for (let step = 0; step < 6 * 30; step++, now += MIN) {
    if (budget.admit(false) === 'admitted') admitted++
  }
  // 3 hours at up to 6/min would be 1080; the hourly cap of 40 limits it to 120.
  expect(admitted).toBe(3 * DEFAULT_LIMITS.hour.requests)
  now = 0
  const daily = new RequestBudget(() => now)
  let total = 0
  for (let step = 0; step < 24 * 60; step++, now += MIN) if (daily.admit(false) === 'admitted') total++
  expect(total).toBe(DEFAULT_LIMITS.day.requests)
  now = DAY + 1
  expect(daily.admit(false)).toBe('admitted')
})

test('owner can reduce limits and disable images', () => {
  const limits = readLimits({ VISIONCLAUDE_REQUESTS_PER_MINUTE: '2', VISIONCLAUDE_IMAGES_PER_MINUTE: '0' })
  const budget = new RequestBudget(() => 0, limits)
  expect(budget.admit(true)).toBe('limited')
  expect(budget.admit(false)).toBe('admitted')
  expect(budget.admit(false)).toBe('admitted')
  expect(budget.admit(false)).toBe('limited')
  const hourly = readLimits({ VISIONCLAUDE_REQUESTS_PER_HOUR: '3', VISIONCLAUDE_IMAGES_PER_DAY: '1' })
  expect(hourly.hour).toEqual({ requests: 3, images: 3 })
  expect(hourly.day).toEqual({ requests: 200, images: 1 })
})

test('invalid or excessive configuration fails closed', () => {
  for (const value of ['0', '7', '-1', '1.5', '', 'NaN', ' 2']) {
    expect(() => readLimits({ VISIONCLAUDE_REQUESTS_PER_MINUTE: value })).toThrow()
  }
  expect(() => readLimits({ VISIONCLAUDE_REQUESTS_PER_MINUTE: '1', VISIONCLAUDE_IMAGES_PER_MINUTE: '2' })).toThrow()
  expect(() => readLimits({ VISIONCLAUDE_REQUESTS_PER_HOUR: '41' })).toThrow()
  expect(() => readLimits({ VISIONCLAUDE_REQUESTS_PER_DAY: '201' })).toThrow()
  expect(() => readLimits({ VISIONCLAUDE_IMAGES_PER_DAY: '61' })).toThrow()
  expect(readLimits({ VISIONCLAUDE_REQUESTS_PER_MINUTE: '1' }).minute).toEqual({ requests: 1, images: 1 })
  expect(() => new RequestBudget(() => 0, { ...DEFAULT_LIMITS, hour: { requests: 1000, images: 0 } })).toThrow()
})

test('admissions are recorded before success and restored after restart', () => {
  let now = 1_000_000
  const store = new MemoryStore()
  const first = new RequestBudget(() => now, DEFAULT_LIMITS, store)
  for (let i = 0; i < 6; i++) expect(first.admit(i < 2)).toBe('admitted')
  expect(store.saved!.requests.length).toBe(6)
  expect(store.saved!.images.length).toBe(2)
  const restarted = new RequestBudget(() => now, DEFAULT_LIMITS, new MemoryStore(store.saved))
  expect(restarted.admit(false)).toBe('limited')
  expect(restarted.snapshot().windows[0]).toEqual({ window: 'minute', seconds: 60, requests: 6, request_limit: 6, images: 2, image_limit: 2 })
  now += MIN
  expect(restarted.admit(false)).toBe('admitted')
})

test('a failed write refuses admission without counting', () => {
  const store = new MemoryStore()
  const budget = new RequestBudget(() => 0, DEFAULT_LIMITS, store)
  store.failSave = true
  expect(budget.admit(false)).toBe('unavailable')
  store.failSave = false
  expect(budget.snapshot().windows[0].requests).toBe(0)
  expect(budget.admit(false)).toBe('admitted')
})

test('untrusted ledgers fail closed', () => {
  const corrupt = new RequestBudget(() => 0, DEFAULT_LIMITS, new MemoryStore(null, true))
  expect(corrupt.invalid).toBe(true)
  expect(corrupt.admit(false)).toBe('unavailable')
  expect(corrupt.snapshot().persistent).toBe(false)
  const future = new RequestBudget(() => 0, DEFAULT_LIMITS, new MemoryStore({ requests: [DAY * 2], images: [] }))
  expect(future.invalid).toBe(true)
})

test('small backwards clock changes keep entries counted', () => {
  let now = 10 * HOUR
  const budget = new RequestBudget(() => now)
  for (let i = 0; i < 6; i++) budget.admit(false)
  now -= HOUR
  expect(budget.admit(false)).toBe('limited')
})

test('ledger parsing rejects malformed data', () => {
  expect(parseLedger('{"version":1,"requests":[1,2],"images":[2]}')).toEqual({ requests: [1, 2], images: [2] })
  for (const raw of ['', '[]', '{"version":2,"requests":[],"images":[]}', '{"version":1,"requests":[-1],"images":[]}',
    '{"version":1,"requests":[1.5],"images":[]}', '{"version":1,"requests":[],"images":[1]}', '{"version":1,"requests":"x","images":[]}',
    JSON.stringify({ version: 1, requests: Array(1001).fill(1), images: [] })])
    expect(() => parseLedger(raw)).toThrow()
})

let dir = ''
beforeEach(() => { dir = mkdtempSync(join(tmpdir(), 'vc-ledger-')) })
afterEach(() => rmSync(dir, { recursive: true, force: true }))

test('file store round-trips privately and atomically', () => {
  const path = join(dir, 'request-ledger.json')
  const store = new FileLedgerStore(path)
  expect(store.load()).toBeNull()
  store.save({ requests: [5, 6], images: [6] })
  expect(statSync(path).mode & 0o777).toBe(0o600)
  expect(JSON.parse(readFileSync(path, 'utf8'))).toEqual({ version: 1, requests: [5, 6], images: [6] })
  expect(store.load()).toEqual({ requests: [5, 6], images: [6] })
  writeFileSync(path + '.tmp', 'stale')
  store.save({ requests: [7], images: [] })
  expect(store.load()).toEqual({ requests: [7], images: [] })
})

test('file store rejects insecure or linked ledgers', () => {
  const path = join(dir, 'request-ledger.json')
  writeFileSync(path, '{"version":1,"requests":[],"images":[]}')
  chmodSync(path, 0o644)
  expect(() => new FileLedgerStore(path).load()).toThrow()
  const link = join(dir, 'linked.json')
  chmodSync(path, 0o600)
  symlinkSync(path, link)
  expect(() => new FileLedgerStore(link).load()).toThrow()
  expect(() => new FileLedgerStore(path, 123456).load()).toThrow()
})
