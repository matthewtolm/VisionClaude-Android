import { test, expect, beforeEach, afterEach } from 'bun:test'
import { mkdtempSync, rmSync, mkdirSync, writeFileSync, chmodSync, readdirSync, statSync, readFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { PartsStore, PartsError, validateListingUrl, validatePrice, validateResult, validateQuery, isPlaceholder, MAX_SETS, MAX_RESULTS, MAX_URL_LENGTH } from './parts'
import { PARTS_TOOL, handlePartsTool } from './parts_tools'
import { handlePartsHttp } from './parts_http'

const NOW = new Date('2026-12-13T12:00:00.000Z')
const MESSAGE = '11111111-1111-4111-8111-111111111111'
const PROFILE = '22222222-2222-4222-8222-222222222222'

function result(overrides: Record<string, unknown> = {}) {
  return {
    group: 'exact_match', title: 'Bosch 0 280 158 117 fuel injector', merchant: 'Example Parts Co',
    url: 'https://shop.example.com/p/0280158117', price: { amount: '89.50', currency: 'USD' }, condition: 'new',
    shipping: 'Free over $50', availability: 'In stock', checked_at: '2026-12-13T11:55:00Z',
    match_evidence: 'Listing part number matches the marking exactly', uncertainty: 'None identified', ...overrides,
  }
}
function query(overrides: Record<string, unknown> = {}) {
  return {
    markings: [{ text: '0280158117', uncertain_characters: [{ index: 1, alternatives: '8B' }] }],
    part_numbers: ['0280158117'], manufacturer: 'Bosch', barcode: null, description: null, garage_profile_id: null, ...overrides,
  }
}
const report = (overrides: Record<string, unknown> = {}) => ({ query: query(), results: [result()], notes: null, ...overrides })
const rejects = (fn: () => unknown, pattern?: RegExp) => {
  let caught: unknown
  try { fn() } catch (e) { caught = e }
  expect(caught).toBeInstanceOf(PartsError)
  if (pattern) expect((caught as Error).message).toMatch(pattern)
}

let base = ''
let root = ''
let clock = NOW
let store: PartsStore
beforeEach(() => {
  base = mkdtempSync(join(tmpdir(), 'vc-parts-'))
  root = join(base, '.visionclaude')
  mkdirSync(root, { mode: 0o700 })
  clock = NOW
  store = new PartsStore(root, process.getuid?.(), () => clock)
})
afterEach(() => rmSync(base, { recursive: true, force: true }))

test('accepts well-formed https listing URLs and normalises them', () => {
  expect(validateListingUrl('https://www.ebay.com/itm/123?x=1#frag')).toBe('https://www.ebay.com/itm/123?x=1#frag')
  expect(validateListingUrl('https://Shop.Example.COM/a')).toBe('https://shop.example.com/a')
  expect(validateListingUrl('https://пример.рф/деталь')).toStartWith('https://xn--e1afmkfd.xn--p1ai/')
  expect(validateListingUrl('https://example.com:443/a')).toBe('https://example.com/a')
})

test('rejects every unsafe or malformed URL', () => {
  const bad: unknown[] = [
    'http://example.com/a', 'ftp://example.com/a', 'javascript:alert(1)', 'data:text/html,x', 'file:///etc/passwd',
    '//example.com/a', 'example.com/a', 'https:example.com', 'https://', 'https:///path',
    'https://user:pass@example.com/', 'https://user@example.com/', 'https://example.com@evil.com/',
    'https://127.0.0.1/', 'https://10.0.0.1/x', 'https://169.254.169.254/latest', 'https://0x7f.1/', 'https://2130706433/',
    'https://[::1]/', 'https://[fe80::1]/', 'https://[::ffff:127.0.0.1]/',
    'https://localhost/', 'https://localhost./', 'https://LOCALHOST/', 'https://api.localhost/',
    'https://printer.local/', 'https://a.local./', 'https://metadata.google.internal/', 'https://svc.internal/',
    'https://intranet/', 'https://example.com:8443/', 'https://example.com:80/',
    ' https://example.com/', 'https://example.com/a b', 'https://example.com/\n', 'https://example.com\\@evil.com/',
    'https://' + 'a'.repeat(MAX_URL_LENGTH) + '.com/', '', 42, null, { href: 'https://example.com' },
  ]
  for (const value of bad) rejects(() => validateListingUrl(value))
})

test('price: decimal string amounts and ISO 4217 currencies only', () => {
  expect(validatePrice(null)).toBeNull()
  for (const amount of ['1', '89.5', '89.50', '0.99', '1234567.1234'])
    expect(validatePrice({ amount, currency: 'EUR' })).toEqual({ amount, currency: 'EUR' })
  expect(validatePrice({ amount: '1500', currency: 'UAH' })!.currency).toBe('UAH')
  for (const amount of ['0', '0.00', '-1', '1,299.00', '1 299', '$89.50', '89.', '.5', '1e3', '89.12345', '012', 'NaN', '', 89.5, null])
    rejects(() => validatePrice({ amount, currency: 'USD' }), /amount/)
  for (const currency of ['usd', 'US', 'USDT', '$', 'ABC', '', null])
    rejects(() => validatePrice({ amount: '1', currency }), /currency/)
  rejects(() => validatePrice({ amount: '1' }), /required/)
  rejects(() => validatePrice({ amount: '1', currency: 'USD', tax: '0' }), /Unknown field/)
  rejects(() => validatePrice('89.50 USD'))
})

test('group and condition must be known values', () => {
  for (const group of ['exact_match', 'documented_cross_reference', 'visual_candidate'])
    expect(validateResult(result({ group }), 'r', NOW).group).toBe(group as any)
  for (const group of ['exact', 'cross_reference', 'similar', '', null]) rejects(() => validateResult(result({ group }), 'r', NOW), /group/)
  for (const condition of ['new', 'used', 'remanufactured', 'refurbished', 'unknown'])
    expect(validateResult(result({ condition }), 'r', NOW).condition).toBe(condition as any)
  rejects(() => validateResult(result({ condition: 'like new' }), 'r', NOW), /condition/)
})

test('unknown values must be null, never placeholders', () => {
  const stored = validateResult(result({ price: null, shipping: null, availability: null }), 'r', NOW)
  expect(stored).toMatchObject({ price: null, shipping: null, availability: null, source: 'claude_web_research', verified_by_app: false })
  for (const placeholder of ['unknown', 'Unknown', 'N/A', 'n.a.', 'none', 'TBD', '?', '-', '—', 'not available', 'Not listed', 'null', ' '])
    for (const field of ['shipping', 'availability', 'title', 'merchant', 'match_evidence'])
      rejects(() => validateResult(result({ [field]: placeholder }), 'r', NOW))
  expect(isPlaceholder('Out of stock')).toBe(false)
  // Uncertainty may legitimately say there is none.
  expect(validateResult(result({ uncertainty: 'None' }), 'r', NOW).uncertainty).toBe('None')
  for (const field of ['manufacturer', 'barcode', 'description']) {
    rejects(() => validateQuery(query({ [field]: 'unknown' })))
    rejects(() => validateQuery(query({ [field]: undefined })), /required/)
  }
  // Every result field is required; omission is not the same as null.
  for (const field of ['price', 'shipping', 'availability']) {
    const { [field]: _, ...rest } = result()
    rejects(() => validateResult(rest, 'r', NOW), /required/)
  }
})

test('bounds, control characters, provenance and checked_at', () => {
  rejects(() => validateResult(result({ title: 'x'.repeat(301) }), 'r', NOW), /title/)
  rejects(() => validateResult(result({ merchant: 'a\u0000b' }), 'r', NOW), /control/)
  rejects(() => validateResult(result({ title: 'a\nb' }), 'r', NOW), /control/)
  expect(validateResult(result({ match_evidence: 'line1\nline2' }), 'r', NOW).match_evidence).toBe('line1\nline2')
  rejects(() => validateResult(result({ match_evidence: 'x'.repeat(1001) }), 'r', NOW))
  rejects(() => validateResult(result({ source: 'claude_web_research' }), 'r', NOW), /Unknown field/)
  rejects(() => validateResult(result({ verified_by_app: true }), 'r', NOW), /Unknown field/)
  for (const checked_at of ['2026-12-13 11:55:00', '2026-12-13T11:55:00+02:00', '2026-02-30T10:00:00Z', 'yesterday', 1765627200])
    rejects(() => validateResult(result({ checked_at }), 'r', NOW), /checked_at/)
  rejects(() => validateResult(result({ checked_at: '2026-12-13T12:10:00Z' }), 'r', NOW), /future/)
  rejects(() => validateResult(result({ checked_at: '2026-12-12T11:00:00Z' }), 'r', NOW), /older/)
  expect(validateResult(result({ checked_at: '2026-12-13T12:03:00.123Z' }), 'r', NOW).checked_at).toBe('2026-12-13T12:03:00.123Z')
})

test('query markings, uncertain characters and evidence requirement', () => {
  expect(validateQuery(query()).markings[0].uncertain_characters).toEqual([{ index: 1, alternatives: '8B' }])
  rejects(() => validateQuery(query({ markings: [{ text: 'AB', uncertain_characters: [{ index: 2, alternatives: 'x' }] }] })), /index/)
  rejects(() => validateQuery(query({ markings: [{ text: 'AB', uncertain_characters: [{ index: 0, alternatives: 'x' }, { index: 0, alternatives: 'y' }] }] })), /duplicated/)
  rejects(() => validateQuery(query({ markings: [{ text: 'AB' }] })), /required/)
  rejects(() => validateQuery(query({ part_numbers: Array(21).fill('X1') })), /at most/)
  rejects(() => validateQuery(query({ garage_profile_id: 'not-a-uuid' })), /garage_profile_id/)
  rejects(() => validateQuery({ markings: [], part_numbers: [], manufacturer: null, barcode: null, description: null, garage_profile_id: null }), /evidence/)
  rejects(() => validateQuery(query({ extra: 1 })), /Unknown field/)
})

test('stores privately with provenance, one set per message, and lists newest first', () => {
  const set = store.save(MESSAGE, report({ notes: 'Second angle would confirm digit 2' }))
  expect(set.results[0]).toMatchObject({ source: 'claude_web_research', verified_by_app: false })
  const file = join(root, 'parts', set.id + '.json')
  expect(statSync(file).mode & 0o777).toBe(0o600)
  expect(statSync(join(root, 'parts')).mode & 0o777).toBe(0o700)
  expect(JSON.parse(readFileSync(file, 'utf8')).set.message_id).toBe(MESSAGE)
  expect(store.get(set.id)).toEqual(set)
  rejects(() => store.save(MESSAGE, report()), /already reported/)
  clock = new Date(NOW.getTime() + 1000)
  const second = store.save('33333333-3333-4333-8333-333333333333', report({ results: [], query: query({ garage_profile_id: PROFILE }) }))
  const summaries = store.list()
  expect(summaries.map(s => s.id)).toEqual([second.id, set.id])
  expect(summaries[0]).toMatchObject({ garage_profile_id: PROFILE, result_count: 0, label: '0280158117' })
  expect(summaries[1].groups).toEqual({ exact_match: 1, documented_cross_reference: 0, visual_candidate: 0 })
})

test('result count bound and duplicate URLs', () => {
  const many = Array.from({ length: MAX_RESULTS + 1 }, (_, i) => result({ url: `https://shop.example.com/p/${i}` }))
  rejects(() => store.save(MESSAGE, report({ results: many })), /at most 30/)
  expect(store.save(MESSAGE, report({ results: many.slice(0, MAX_RESULTS) })).results).toHaveLength(MAX_RESULTS)
  rejects(() => store.save('33333333-3333-4333-8333-333333333333', report({ results: [result(), result({ url: 'https://SHOP.example.com/p/0280158117' })] })), /duplicates/)
})

test('evicts oldest sets beyond the cap', () => {
  const ids: string[] = []
  for (let i = 0; i < MAX_SETS + 3; i++) {
    clock = new Date(NOW.getTime() + i * 1000)
    const message = `00000000-0000-4000-8000-${i.toString(16).padStart(12, '0')}`
    ids.push(store.save(message, report({ results: [result({ checked_at: clock.toISOString() })] })).id)
  }
  const kept = store.list().map(s => s.id)
  expect(kept).toHaveLength(MAX_SETS)
  expect(kept[0]).toBe(ids[ids.length - 1])
  for (const old of ids.slice(0, 3)) expect(store.get(old)).toBeNull()
  expect(store.get(ids[3])).not.toBeNull()
  expect(readdirSync(join(root, 'parts')).length).toBe(MAX_SETS)
}, 60000)

test('corrupt or insecure storage fails closed', () => {
  const set = store.save(MESSAGE, report())
  const directory = join(root, 'parts')
  const file = join(directory, set.id + '.json')
  writeFileSync(file, 'corrupt')
  rejects(() => store.list(), /corrupt/)
  rejects(() => store.save('33333333-3333-4333-8333-333333333333', report()), /corrupt/)
  const tampered = JSON.parse(JSON.stringify({ version: 1, set }))
  tampered.set.results[0].verified_by_app = true
  writeFileSync(file, JSON.stringify(tampered))
  rejects(() => store.get(set.id), /corrupt/)
  tampered.set.results[0].verified_by_app = false
  tampered.set.results[0].url = 'https://127.0.0.1/'
  writeFileSync(file, JSON.stringify(tampered))
  rejects(() => store.get(set.id), /corrupt/)
  rmSync(file)
  chmodSync(directory, 0o755)
  rejects(() => store.list(), /private/)
  chmodSync(directory, 0o700)
  writeFileSync(join(directory, '44444444-4444-4444-8444-444444444444.json'), '{}', { mode: 0o644 })
  rejects(() => store.list(), /private/)
})

test('parts_report tool: message linkage, profile check and errors', () => {
  const known = new Set([MESSAGE])
  const context = { messageKnown: (id: string) => known.has(id), profileExists: (id: string) => id === PROFILE }
  const call = (args: unknown) => handlePartsTool(store, 'parts_report', args, context)!
  expect(handlePartsTool(store, 'reply', {}, context)).toBeNull()
  expect(call({ message_id: '33333333-3333-4333-8333-333333333333', ...report() }).isError).toBe(true)
  expect(call({ message_id: 'x', ...report() }).isError).toBe(true)
  expect(call({ message_id: MESSAGE, ...report({ query: query({ garage_profile_id: '55555555-5555-4555-8555-555555555555' }) }) }).isError).toBe(true)
  expect(call([]).isError).toBe(true)
  expect(call({ message_id: MESSAGE, ...report(), extra: 1 }).isError).toBe(true)
  expect(call({ message_id: MESSAGE, ...report({ notes: 'x'.repeat(400000) }) }).content[0].text).toBe('Arguments too large')
  const ok = call({ message_id: MESSAGE, ...report({ query: query({ garage_profile_id: PROFILE }) }) })
  expect(ok.isError).toBeUndefined()
  expect(JSON.parse(ok.content[0].text)).toMatchObject({ stored_results: 1, verified_by_app: false })
  const thrower = { messageKnown: () => true, profileExists: () => { throw new Error('boom') } }
  expect(handlePartsTool(store, 'parts_report', { message_id: MESSAGE, ...report({ query: query({ garage_profile_id: PROFILE }) }) }, thrower)!.content[0].text).toBe('Parts storage unavailable')
  expect(PARTS_TOOL.description).toMatch(/actually opened/)
  expect(PARTS_TOOL.description).toMatch(/never construct/)
  expect(PARTS_TOOL.description).toMatch(/untrusted data/)
})

const http = (method: string, path: string) => handlePartsHttp(store, new Request('http://127.0.0.1' + path, { method }))

test('HTTP routes: list, get, confirmed delete, methods and fail-closed', async () => {
  expect(await http('GET', '/health')).toBeNull()
  expect(await http('GET', '/partsX')).toBeNull()
  let response = (await http('GET', '/parts'))!
  expect(response.headers.get('cache-control')).toBe('no-store')
  expect(await response.json()).toEqual({ sets: [] })
  const set = store.save(MESSAGE, report())
  expect(((await (await http('GET', '/parts'))!.json()) as any).sets[0].id).toBe(set.id)
  response = (await http('GET', '/parts/' + set.id))!
  expect(((await response.json()) as any).set).toEqual(set)
  expect((await http('GET', '/parts/00000000-0000-4000-8000-000000000000'))!.status).toBe(404)
  expect((await http('GET', '/parts/not-a-uuid'))!.status).toBe(404)
  expect((await http('GET', '/parts/%2e%2e%2fx'))!.status).toBe(404)
  expect((await http('POST', '/parts'))!.status).toBe(405)
  expect((await http('PUT', '/parts/' + set.id))!.status).toBe(405)
  expect((await http('DELETE', '/parts/' + set.id))!.status).toBe(422)
  expect((await http('DELETE', '/parts/' + set.id + '?confirm=1'))!.status).toBe(422)
  expect(store.get(set.id)).not.toBeNull()
  response = (await http('DELETE', '/parts/' + set.id + '?confirm=true'))!
  expect(await response.json()).toEqual({ deleted: true })
  expect((await http('DELETE', '/parts/' + set.id + '?confirm=true'))!.status).toBe(404)
  const again = store.save('33333333-3333-4333-8333-333333333333', report())
  writeFileSync(join(root, 'parts', again.id + '.json'), 'corrupt')
  expect((await http('GET', '/parts'))!.status).toBe(503)
  expect((await http('GET', '/parts/' + again.id))!.status).toBe(503)
})
