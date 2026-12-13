// Visual Part Finder: validation and private storage for part-search result sets reported by Claude.
// Claude Code does the searching with its own web tools; this module never fetches anything. Every
// listing is untrusted data from Claude's web research: URLs are checked structurally (https, public
// hostname, no credentials) but are NOT verified by the app, and are stored as such.
// Unknown stays unknown: optional values must be null, and common placeholders ("unknown", "n/a") are
// rejected so they cannot masquerade as data. Storage fails closed, like the garage.
import { closeSync, fsyncSync, lstatSync, mkdirSync, openSync, readdirSync, readFileSync, renameSync, unlinkSync, writeSync, constants } from 'node:fs'
import { join } from 'node:path'
import { randomUUID } from 'node:crypto'

export const MAX_SETS = 200
export const MAX_RESULTS = 30
export const MAX_SET_BYTES = 262144
export const MAX_URL_LENGTH = 2048
export const MAX_MARKINGS = 20
export const MAX_PART_NUMBERS = 20
export const MAX_UNCERTAIN = 32
/** Listings must have been seen recently: at most this old, and not in the future beyond clock skew. */
export const MAX_CHECKED_AGE_MS = 24 * 3600 * 1000
export const MAX_CHECKED_SKEW_MS = 5 * 60 * 1000
const MAX_DIRECTORY_ENTRIES = 2 * MAX_SETS + 16

export const GROUPS = ['exact_match', 'documented_cross_reference', 'visual_candidate'] as const
export const CONDITIONS = ['new', 'used', 'remanufactured', 'refurbished', 'unknown'] as const
export type Group = typeof GROUPS[number]
export type Condition = typeof CONDITIONS[number]

export type Marking = { text: string; uncertain_characters: { index: number; alternatives: string }[] }
export type PartQuery = {
  markings: Marking[]
  part_numbers: string[]
  manufacturer: string | null
  barcode: string | null
  description: string | null
  garage_profile_id: string | null
}
export type Price = { amount: string; currency: string }
export type PartResult = {
  group: Group
  title: string
  merchant: string
  url: string
  price: Price | null
  condition: Condition
  shipping: string | null
  availability: string | null
  checked_at: string
  match_evidence: string
  uncertainty: string
  source: 'claude_web_research'
  verified_by_app: false
}
export type PartSet = {
  id: string
  message_id: string
  garage_profile_id: string | null
  created_at: string
  query: PartQuery
  results: PartResult[]
  notes: string | null
}
export type PartSetSummary = {
  id: string
  message_id: string
  garage_profile_id: string | null
  created_at: string
  label: string
  result_count: number
  groups: Record<Group, number>
}

/** A validation or storage failure whose message is safe to return to Claude. */
export class PartsError extends Error {}
function fail(message: string): never { throw new PartsError(message) }

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/
const ISO_UTC = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,3})?Z$/
const SINGLE_LINE_BAD = /[\u0000-\u001f\u007f-\u009f\u2028\u2029]/
const MULTI_LINE_BAD = /[\u0000-\u0008\u000b-\u001f\u007f-\u009f\u2028\u2029]/
const AMOUNT = /^(0|[1-9]\d{0,9})(\.\d{1,4})?$/
const CURRENCY = /^[A-Z]{3}$/
const CURRENCIES: ReadonlySet<string> | null = (() => {
  try { return new Set((Intl as any).supportedValuesOf('currency') as string[]) } catch { return null }
})()
// Normalised (lowercase, letters/digits only) values that mean "unknown" and must be sent as null.
const PLACEHOLDERS = new Set(['', 'unknown', 'na', 'none', 'null', 'nil', 'undefined', 'tbd', 'tba', 'notavailable',
  'notlisted', 'notknown', 'unspecified', 'notspecified', 'notprovided', 'notstated', 'unavailableinfo', 'nodata',
  'noinfo', 'notapplicable', 'placeholder', 'example', 'xxx', 'unk'])

export function isUuid(value: unknown): value is string { return typeof value === 'string' && UUID.test(value) }
function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value) && Object.getPrototypeOf(value) === Object.prototype
}
function exactKeys(value: Record<string, unknown>, keys: readonly string[], what: string) {
  for (const key of Object.keys(value)) if (!keys.includes(key)) fail(`Unknown field ${what}.${key.slice(0, 40)}`)
  for (const key of keys) if (value[key] === undefined) fail(`${what}.${key} is required (use null when unknown)`)
}
export function isPlaceholder(value: string): boolean {
  return PLACEHOLDERS.has(value.normalize('NFKC').toLowerCase().replace(/[^\p{L}\p{N}]/gu, ''))
}
function text(value: unknown, field: string, max: number, options: { multiline?: boolean; placeholderCheck?: boolean } = {}): string {
  if (typeof value !== 'string') fail(`${field} must be a string`)
  const trimmed = value.trim()
  if (trimmed.length < 1 || trimmed.length > max) fail(`${field} must be 1-${max} characters`)
  if ((options.multiline ? MULTI_LINE_BAD : SINGLE_LINE_BAD).test(trimmed)) fail(`${field} contains control characters`)
  if (options.placeholderCheck !== false && isPlaceholder(trimmed)) fail(`${field} is a placeholder; use null when unknown`)
  return trimmed
}
function nullableText(value: unknown, field: string, max: number, multiline = false): string | null {
  return value === null ? null : text(value, field, max, { multiline })
}
function oneOf<T extends string>(value: unknown, options: readonly T[], field: string): T {
  if (typeof value !== 'string' || !options.includes(value as T)) fail(`${field} must be one of: ${options.join(', ')}`)
  return value as T
}
function timestamp(value: unknown, field: string): string {
  if (typeof value !== 'string' || !ISO_UTC.test(value) || Number.isNaN(Date.parse(value))) fail(`${field} must be an ISO UTC timestamp (YYYY-MM-DDTHH:MM:SSZ)`)
  if (new Date(value).toISOString().slice(0, 19) !== value.slice(0, 19)) fail(`${field} is not a valid time`)
  return value
}
function list(value: unknown, field: string, max: number): unknown[] {
  if (!Array.isArray(value) || value.length > max) fail(`${field} must be a list of at most ${max} items`)
  return value
}

const IPV4 = /^\d{1,3}(\.\d{1,3}){3}$/
const BLOCKED_SUFFIXES = ['.localhost', '.local', '.internal', '.localdomain', '.home.arpa', '.lan', '.intranet', '.corp', '.private']

/**
 * Validates a listing URL structurally. The URL is never fetched by VisionClaude; this only ensures
 * the Android app is handed an https link to a public DNS name without embedded credentials.
 */
export function validateListingUrl(value: unknown, field = 'url'): string {
  if (typeof value !== 'string') fail(`${field} must be a string`)
  if (value.length < 1 || value.length > MAX_URL_LENGTH) fail(`${field} must be 1-${MAX_URL_LENGTH} characters`)
  if (/[\s\u0000-\u001f\u007f-\u009f\\]/.test(value)) fail(`${field} contains whitespace, control characters or backslashes`)
  if (!/^https:\/\//i.test(value)) fail(`${field} must be an https URL`)
  let url: URL
  try { url = new URL(value) } catch { fail(`${field} is not a valid URL`) }
  if (url.protocol !== 'https:') fail(`${field} must be an https URL`)
  if (url.username !== '' || url.password !== '' || /^https:\/\/[^/?#]*@/i.test(value)) fail(`${field} must not contain credentials`)
  if (url.port !== '') fail(`${field} must not specify a port`)
  const host = url.hostname.toLowerCase().replace(/\.$/, '')
  if (!host) fail(`${field} has no hostname`)
  if (host.startsWith('[') || host.includes(':') || IPV4.test(host)) fail(`${field} must use a hostname, not an IP address`)
  if (host === 'localhost' || BLOCKED_SUFFIXES.some(suffix => host.endsWith(suffix)) || ['local', 'internal'].includes(host))
    fail(`${field} must use a public hostname`)
  if (!host.includes('.')) fail(`${field} must use a fully qualified public hostname`)
  if (!/^[a-z0-9.-]+$/.test(host) || host.split('.').some(label => !label || label.length > 63 || label.startsWith('-') || label.endsWith('-')))
    fail(`${field} has an invalid hostname`)
  if (/^\d+$/.test(host.split('.').pop()!)) fail(`${field} must use a hostname, not an IP address`)
  if (url.href.length > MAX_URL_LENGTH) fail(`${field} must be at most ${MAX_URL_LENGTH} characters`)
  return url.href
}

export function validatePrice(value: unknown, field = 'price'): Price | null {
  if (value === null) return null
  if (!isPlainObject(value)) fail(`${field} must be {amount, currency} or null`)
  exactKeys(value, ['amount', 'currency'], field)
  if (typeof value.amount !== 'string' || !AMOUNT.test(value.amount))
    fail(`${field}.amount must be a decimal string such as "129.99" (no symbols, separators or exponent)`)
  if (/^0(\.0+)?$/.test(value.amount)) fail(`${field}.amount must be positive; use price null when unknown`)
  if (typeof value.currency !== 'string' || !CURRENCY.test(value.currency) || (CURRENCIES !== null && !CURRENCIES.has(value.currency)))
    fail(`${field}.currency must be an ISO 4217 code such as USD`)
  return { amount: value.amount, currency: value.currency }
}

function parseMarking(value: unknown, field: string): Marking {
  if (!isPlainObject(value)) fail(`${field} must be an object`)
  exactKeys(value, ['text', 'uncertain_characters'], field)
  const markingText = text(value.text, field + '.text', 200)
  const seen = new Set<number>()
  const uncertain = list(value.uncertain_characters, field + '.uncertain_characters', MAX_UNCERTAIN).map((raw, i) => {
    const f = `${field}.uncertain_characters[${i}]`
    if (!isPlainObject(raw)) fail(f + ' must be an object')
    exactKeys(raw, ['index', 'alternatives'], f)
    if (!Number.isSafeInteger(raw.index) || (raw.index as number) < 0 || (raw.index as number) >= markingText.length)
      fail(`${f}.index must be a 0-based character position within text`)
    if (seen.has(raw.index as number)) fail(`${f}.index is duplicated`)
    seen.add(raw.index as number)
    return { index: raw.index as number, alternatives: text(raw.alternatives, f + '.alternatives', 16, { placeholderCheck: false }) }
  })
  return { text: markingText, uncertain_characters: uncertain.sort((a, b) => a.index - b.index) }
}

const QUERY_KEYS = ['markings', 'part_numbers', 'manufacturer', 'barcode', 'description', 'garage_profile_id'] as const
export function validateQuery(value: unknown): PartQuery {
  if (!isPlainObject(value)) fail('query must be an object')
  exactKeys(value, QUERY_KEYS, 'query')
  const query: PartQuery = {
    markings: list(value.markings, 'query.markings', MAX_MARKINGS).map((m, i) => parseMarking(m, `query.markings[${i}]`)),
    part_numbers: list(value.part_numbers, 'query.part_numbers', MAX_PART_NUMBERS).map((p, i) => text(p, `query.part_numbers[${i}]`, 64)),
    manufacturer: nullableText(value.manufacturer, 'query.manufacturer', 128),
    barcode: nullableText(value.barcode, 'query.barcode', 128),
    description: nullableText(value.description, 'query.description', 1000, true),
    garage_profile_id: null,
  }
  if (value.garage_profile_id !== null) {
    if (!isUuid(value.garage_profile_id)) fail('query.garage_profile_id must be a lowercase UUID or null')
    query.garage_profile_id = value.garage_profile_id
  }
  if (!query.markings.length && !query.part_numbers.length && !query.manufacturer && !query.barcode && !query.description)
    fail('query needs identification evidence: markings, part_numbers, manufacturer, barcode or description')
  return query
}

const RESULT_INPUT_KEYS = ['group', 'title', 'merchant', 'url', 'price', 'condition', 'shipping', 'availability', 'checked_at', 'match_evidence', 'uncertainty'] as const
const RESULT_STORED_KEYS = [...RESULT_INPUT_KEYS, 'source', 'verified_by_app'] as const

/** Validates one reported listing; `now` bounds checked_at to recent, non-future times. */
export function validateResult(value: unknown, field: string, now: Date, stored = false): PartResult {
  if (!isPlainObject(value)) fail(`${field} must be an object`)
  exactKeys(value, stored ? RESULT_STORED_KEYS : RESULT_INPUT_KEYS, field)
  if (stored && (value.source !== 'claude_web_research' || value.verified_by_app !== false)) fail(`${field} provenance is invalid`)
  const checkedAt = timestamp(value.checked_at, field + '.checked_at')
  if (!stored) {
    const age = now.getTime() - Date.parse(checkedAt)
    if (age < -MAX_CHECKED_SKEW_MS) fail(`${field}.checked_at is in the future`)
    if (age > MAX_CHECKED_AGE_MS) fail(`${field}.checked_at is older than 24 hours; report only listings opened in this session`)
  }
  return {
    group: oneOf(value.group, GROUPS, field + '.group'),
    title: text(value.title, field + '.title', 300),
    merchant: text(value.merchant, field + '.merchant', 128),
    url: validateListingUrl(value.url, field + '.url'),
    price: validatePrice(value.price, field + '.price'),
    condition: oneOf(value.condition, CONDITIONS, field + '.condition'),
    shipping: nullableText(value.shipping, field + '.shipping', 300),
    availability: nullableText(value.availability, field + '.availability', 200),
    checked_at: checkedAt,
    match_evidence: text(value.match_evidence, field + '.match_evidence', 1000, { multiline: true }),
    // "None identified" is a legitimate uncertainty statement, so placeholders are not rejected here.
    uncertainty: text(value.uncertainty, field + '.uncertainty', 1000, { multiline: true, placeholderCheck: false }),
    source: 'claude_web_research',
    verified_by_app: false,
  }
}

function validateResults(value: unknown, now: Date, stored: boolean): PartResult[] {
  const results = list(value, 'results', MAX_RESULTS).map((r, i) => validateResult(r, `results[${i}]`, now, stored))
  const urls = new Set<string>()
  for (const [i, r] of results.entries()) {
    if (urls.has(r.url)) fail(`results[${i}].url duplicates an earlier listing`)
    urls.add(r.url)
  }
  return results
}

/** Validates parts_report arguments (without message_id). */
export function validateReport(args: Record<string, unknown>, now: Date): { query: PartQuery; results: PartResult[]; notes: string | null } {
  exactKeys(args, ['query', 'results', 'notes'], 'arguments')
  return { query: validateQuery(args.query), results: validateResults(args.results, now, false), notes: nullableText(args.notes, 'notes', 4000, true) }
}

/** Strictly validates a stored set. */
export function parseSet(value: unknown): PartSet {
  if (!isPlainObject(value)) fail('Set must be an object')
  exactKeys(value, ['id', 'message_id', 'garage_profile_id', 'created_at', 'query', 'results', 'notes'], 'set')
  if (!isUuid(value.id) || !isUuid(value.message_id)) fail('Set ids must be UUIDs')
  const query = validateQuery(value.query)
  if (value.garage_profile_id !== query.garage_profile_id) fail('Set garage profile does not match its query')
  return {
    id: value.id, message_id: value.message_id, garage_profile_id: query.garage_profile_id,
    created_at: timestamp(value.created_at, 'created_at'), query,
    results: validateResults(value.results, new Date(0), true), notes: nullableText(value.notes, 'notes', 4000, true),
  }
}

export function summarize(set: PartSet): PartSetSummary {
  const q = set.query
  const label = (q.part_numbers[0] ?? q.markings[0]?.text ?? [q.manufacturer, q.description].filter(Boolean).join(' ')).slice(0, 120)
  const groups = Object.fromEntries(GROUPS.map(g => [g, set.results.filter(r => r.group === g).length])) as Record<Group, number>
  return { id: set.id, message_id: set.message_id, garage_profile_id: set.garage_profile_id, created_at: set.created_at, label, result_count: set.results.length, groups }
}

/** Result-set store rooted at a private directory such as ~/.visionclaude/parts. */
export class PartsStore {
  constructor(private stateRoot: string, private uid: number | undefined = process.getuid?.(), private now: () => Date = () => new Date()) {}
  get directory() { return join(this.stateRoot, 'parts') }

  private checkDirectory(path: string) {
    const info = lstatSync(path)
    if (!info.isDirectory() || (info.mode & 0o077) !== 0 || (this.uid !== undefined && info.uid !== this.uid))
      fail('Parts storage is not a private directory owned by this user')
  }
  private exists(): boolean {
    for (const path of [this.stateRoot, this.directory]) {
      try { this.checkDirectory(path) } catch (error: any) {
        if (error?.code === 'ENOENT') return false
        if (error instanceof PartsError) throw error
        fail('Parts storage unavailable')
      }
    }
    return true
  }
  private ensure() {
    for (const path of [this.stateRoot, this.directory]) {
      try { mkdirSync(path, { mode: 0o700 }) } catch (error: any) { if (error?.code !== 'EEXIST') fail('Parts storage unavailable') }
      try { this.checkDirectory(path) } catch (error) { if (error instanceof PartsError) throw error; fail('Parts storage unavailable') }
    }
  }
  private syncDirectory() {
    const dir = openSync(this.directory, constants.O_RDONLY)
    try { fsyncSync(dir) } finally { closeSync(dir) }
  }
  private readPrivate(path: string): string | null {
    let info
    try { info = lstatSync(path) } catch (error: any) {
      if (error?.code === 'ENOENT') return null
      fail('Parts storage unavailable')
    }
    if (!info.isFile() || (info.mode & 0o077) !== 0 || (this.uid !== undefined && info.uid !== this.uid) || info.size > MAX_SET_BYTES)
      fail('Parts file is not a private regular file within size limits')
    const fd = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW)
    try { return readFileSync(fd, 'utf8') } finally { closeSync(fd) }
  }
  private writeAtomic(path: string, data: string) {
    const temporary = path + '.tmp'
    try { unlinkSync(temporary) } catch (error: any) { if (error?.code !== 'ENOENT') fail('Parts storage unavailable') }
    const fd = openSync(temporary, 'wx', 0o600)
    try {
      writeSync(fd, data)
      fsyncSync(fd)
    } finally { closeSync(fd) }
    renameSync(temporary, path)
    this.syncDirectory()
  }
  private setPath(id: string) {
    if (!isUuid(id)) fail('id must be a lowercase UUID')
    return join(this.directory, id + '.json')
  }
  private ids(): string[] {
    if (!this.exists()) return []
    const entries = readdirSync(this.directory)
    if (entries.length > MAX_DIRECTORY_ENTRIES) fail('Parts directory has too many entries')
    const ids = entries.filter(name => /^[0-9a-f-]{36}\.json$/.test(name)).map(name => name.slice(0, 36)).filter(isUuid)
    if (ids.length > MAX_SETS) fail('Parts storage has too many result sets')
    return ids.sort()
  }

  get(id: string): PartSet | null {
    const path = this.setPath(id)
    if (!this.exists()) return null
    const raw = this.readPrivate(path)
    if (raw === null) return null
    let data: any
    try { data = JSON.parse(raw) } catch { fail(`Parts set ${id} is corrupt`) }
    if (!isPlainObject(data) || data.version !== 1) fail(`Parts set ${id} has an unsupported format`)
    let set: PartSet
    try { set = parseSet(data.set) } catch { fail(`Parts set ${id} is corrupt`) }
    if (set.id !== id) fail(`Parts set ${id} does not match its file name`)
    return set
  }
  /** Every set, newest first; any untrusted file fails the whole listing closed. */
  all(): PartSet[] {
    return this.ids().map(id => this.get(id)!).filter(Boolean)
      .sort((a, b) => b.created_at.localeCompare(a.created_at) || b.id.localeCompare(a.id))
  }
  list(): PartSetSummary[] { return this.all().map(summarize) }

  /** Validates and stores a report, evicting the oldest sets beyond MAX_SETS. One set per message. */
  save(messageId: string, args: Record<string, unknown>): PartSet {
    if (!isUuid(messageId)) fail('message_id must be a lowercase UUID')
    const now = this.now()
    const report = validateReport(args, now)
    const existing = this.all()
    if (existing.some(s => s.message_id === messageId)) fail('A result set was already reported for this message')
    const set = parseSet({ id: randomUUID(), message_id: messageId, garage_profile_id: report.query.garage_profile_id,
      created_at: now.toISOString(), query: report.query, results: report.results, notes: report.notes })
    const data = JSON.stringify({ version: 1, set })
    if (Buffer.byteLength(data) > MAX_SET_BYTES) fail(`Result set would exceed ${MAX_SET_BYTES} bytes`)
    this.ensure()
    // Oldest first, so the newest MAX_SETS - 1 survive alongside the new set.
    for (const old of existing.slice(MAX_SETS - 1)) unlinkSync(this.setPath(old.id))
    this.writeAtomic(this.setPath(set.id), data)
    return set
  }

  /** Deletes one set. Exposed only through the confirmed HTTP route, not as an MCP tool. */
  delete(id: string): boolean {
    const path = this.setPath(id)
    if (!this.get(id)) return false
    unlinkSync(path)
    this.syncDirectory()
    return true
  }
}
