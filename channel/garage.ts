// Universal vehicle/equipment garage: private, bounded, atomically written profile store.
// Fails closed: an untrusted directory or file makes the store unavailable rather than guessed.
// Unknown stays unknown: every attribute except id/name/category is optional, and every
// identity/configuration value records whether it was user-entered, observed, documented or decoded.
import { closeSync, fsyncSync, lstatSync, mkdirSync, openSync, readdirSync, readFileSync, renameSync, unlinkSync, writeSync, constants } from 'node:fs'
import { join } from 'node:path'
import { randomUUID } from 'node:crypto'
import { normalizeVin, VIN_PATTERN } from './vin'

export const MAX_PROFILES = 500
export const MAX_PROFILE_BYTES = 65536
export const MAX_ACTIVE_BYTES = 256
const MAX_DIRECTORY_ENTRIES = 2 * MAX_PROFILES + 16
export const MAX_MODIFICATIONS = 50
export const MAX_REPAIRS = 200
export const MAX_PARTS = 50

export const CATEGORIES = ['passenger', 'light_truck', 'commercial_truck', 'bus', 'motorcycle', 'rv', 'agriculture', 'construction', 'marine', 'industrial', 'other'] as const
export const FUELS = ['gasoline', 'diesel', 'hybrid', 'phev', 'ev', 'other', 'unknown'] as const
export const SOURCES = ['user', 'camera_observed', 'document', 'decoded'] as const
export const UNITS = ['km', 'mi', 'hours'] as const
export type Category = typeof CATEGORIES[number]
export type Fuel = typeof FUELS[number]
export type Source = typeof SOURCES[number]
export type Unit = typeof UNITS[number]
export type Sourced<T> = { value: T; source: Source }

export const IDENTITY_FIELDS = ['vin', 'serial', 'manual_identity'] as const
export const TEXT_ATTRIBUTES = ['make', 'model', 'market', 'trim', 'engine', 'transmission', 'drivetrain'] as const
export type Identity = { vin?: Sourced<string>; serial?: Sourced<string>; manual_identity?: Sourced<string> }
export type RepairEntry = { id: string; date: string; odometer?: number; unit?: Unit; description: string; parts?: string[]; recorded_at: string }
export type Profile = {
  id: string
  name: string
  category: Category
  identity: Identity
  make?: Sourced<string>; model?: Sourced<string>; year?: Sourced<number>; market?: Sourced<string>; trim?: Sourced<string>
  engine?: Sourced<string>; transmission?: Sourced<string>; drivetrain?: Sourced<string>; fuel?: Sourced<Fuel>
  modifications?: string[]
  notes?: string
  repair_history: RepairEntry[]
  created_at: string
  updated_at: string
}

/** A validation or storage failure whose message is safe to return to Claude. */
export class GarageError extends Error {}
function fail(message: string): never { throw new GarageError(message) }

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/
const ISO_UTC = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,3})?Z$/
// Single-line text: no C0/C1 controls. Multi-line text additionally allows tab and newline.
const SINGLE_LINE_BAD = /[\u0000-\u001f\u007f-\u009f\u2028\u2029]/
const MULTI_LINE_BAD = /[\u0000-\u0008\u000b-\u001f\u007f-\u009f\u2028\u2029]/
const MIN_YEAR = 1860
const MAX_YEAR = 2100

export function isUuid(value: unknown): value is string { return typeof value === 'string' && UUID.test(value) }
function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value) && Object.getPrototypeOf(value) === Object.prototype
}
export function rejectUnknownKeys(value: Record<string, unknown>, allowed: readonly string[], what: string) {
  for (const key of Object.keys(value)) if (!allowed.includes(key)) fail(`Unknown field ${what}.${key.slice(0, 40)}`)
}
export function text(value: unknown, field: string, max: number, multiline = false, min = 1): string {
  if (typeof value !== 'string') fail(`${field} must be a string`)
  const trimmed = value.trim()
  if (trimmed.length < min || trimmed.length > max) fail(`${field} must be ${min}-${max} characters`)
  if ((multiline ? MULTI_LINE_BAD : SINGLE_LINE_BAD).test(trimmed)) fail(`${field} contains control characters`)
  return trimmed
}
function oneOf<T extends string>(value: unknown, options: readonly T[], field: string): T {
  if (typeof value !== 'string' || !options.includes(value as T)) fail(`${field} must be one of: ${options.join(', ')}`)
  return value as T
}
export function isoDate(value: unknown, field: string): string {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(value)) fail(`${field} must be YYYY-MM-DD`)
  const parsed = new Date(value + 'T00:00:00Z')
  if (Number.isNaN(parsed.getTime()) || parsed.toISOString().slice(0, 10) !== value) fail(`${field} is not a calendar date`)
  const year = Number(value.slice(0, 4))
  if (year < MIN_YEAR || year > MAX_YEAR) fail(`${field} year out of range`)
  return value
}
function timestamp(value: unknown, field: string): string {
  if (typeof value !== 'string' || !ISO_UTC.test(value) || Number.isNaN(Date.parse(value))) fail(`${field} must be an ISO UTC timestamp`)
  return value
}
function sourced<T>(value: unknown, field: string, parse: (v: unknown, f: string) => T): Sourced<T> {
  if (!isPlainObject(value)) fail(`${field} must be an object {value, source}`)
  rejectUnknownKeys(value, ['value', 'source'], field)
  return { value: parse(value.value, field + '.value'), source: oneOf(value.source, SOURCES, field + '.source') }
}
function vinValue(value: unknown, field: string): string {
  if (typeof value !== 'string' || value.length > 64) fail(`${field} must be a string`)
  const normalized = normalizeVin(value)
  if (!VIN_PATTERN.test(normalized)) fail(`${field} must be 17 characters without I, O or Q; store other identifiers as serial or manual_identity`)
  return normalized
}
function yearValue(value: unknown, field: string): number {
  if (!Number.isSafeInteger(value) || (value as number) < MIN_YEAR || (value as number) > MAX_YEAR) fail(`${field} must be an integer ${MIN_YEAR}-${MAX_YEAR}`)
  return value as number
}
function stringList(value: unknown, field: string, maxItems: number, maxLength: number): string[] {
  if (!Array.isArray(value) || value.length > maxItems) fail(`${field} must be a list of at most ${maxItems} items`)
  return value.map((item, i) => text(item, `${field}[${i}]`, maxLength))
}

export function parseIdentity(value: unknown, field = 'identity'): Identity {
  if (!isPlainObject(value)) fail(`${field} must be an object`)
  rejectUnknownKeys(value, IDENTITY_FIELDS, field)
  const identity: Identity = {}
  if (value.vin !== undefined) identity.vin = sourced(value.vin, field + '.vin', vinValue)
  if (value.serial !== undefined) identity.serial = sourced(value.serial, field + '.serial', (v, f) => text(v, f, 64))
  if (value.manual_identity !== undefined) identity.manual_identity = sourced(value.manual_identity, field + '.manual_identity', (v, f) => text(v, f, 200))
  return identity
}

/** Parses one repair entry body (without id/recorded_at). */
export function parseRepairInput(value: Record<string, unknown>, field = 'repair'): Omit<RepairEntry, 'id' | 'recorded_at'> {
  const entry: Omit<RepairEntry, 'id' | 'recorded_at'> = { date: isoDate(value.date, field + '.date'), description: text(value.description, field + '.description', 2000, true) }
  if (value.odometer !== undefined) {
    if (typeof value.odometer !== 'number' || !Number.isFinite(value.odometer) || value.odometer < 0 || value.odometer > 100_000_000)
      fail(`${field}.odometer must be a number 0-100000000`)
    entry.odometer = value.odometer
    entry.unit = oneOf(value.unit, UNITS, field + '.unit')
  } else if (value.unit !== undefined) fail(`${field}.unit requires odometer`)
  if (value.parts !== undefined) entry.parts = stringList(value.parts, field + '.parts', MAX_PARTS, 200)
  return entry
}

const PROFILE_KEYS = ['id', 'name', 'category', 'identity', ...TEXT_ATTRIBUTES, 'year', 'fuel', 'modifications', 'notes', 'repair_history', 'created_at', 'updated_at'] as const
/** Fields Claude may set through upsert; repair history is append-only through add_repair. */
export const EDITABLE_FIELDS = ['name', 'category', 'identity', ...TEXT_ATTRIBUTES, 'year', 'fuel', 'modifications', 'notes'] as const
export const CLEARABLE_FIELDS = EDITABLE_FIELDS.filter(f => f !== 'name' && f !== 'category')

/** Applies one editable field to a profile under construction. */
export function applyField(profile: Record<string, unknown>, key: string, value: unknown) {
  switch (key) {
    case 'name': profile.name = text(value, 'name', 64); break
    case 'category': profile.category = oneOf(value, CATEGORIES, 'category'); break
    case 'identity': profile.identity = parseIdentity(value); break
    case 'year': profile.year = sourced(value, 'year', yearValue); break
    case 'fuel': profile.fuel = sourced(value, 'fuel', (v, f) => oneOf(v, FUELS, f)); break
    case 'modifications': profile.modifications = stringList(value, 'modifications', MAX_MODIFICATIONS, 500); break
    case 'notes': profile.notes = text(value, 'notes', 8000, true, 0); break
    default:
      if ((TEXT_ATTRIBUTES as readonly string[]).includes(key)) { profile[key] = sourced(value, key, (v, f) => text(v, f, 128)); break }
      fail(`Unknown field ${key.slice(0, 40)}`)
  }
}

/** Strictly validates a complete stored profile. */
export function parseProfile(value: unknown): Profile {
  if (!isPlainObject(value)) fail('Profile must be an object')
  rejectUnknownKeys(value, PROFILE_KEYS, 'profile')
  if (!isUuid(value.id)) fail('Profile id must be a UUID')
  if (value.name === undefined || value.category === undefined) fail('Profile requires name and category')
  const profile: Record<string, unknown> = { id: value.id, identity: {} }
  for (const key of EDITABLE_FIELDS) if (value[key] !== undefined) applyField(profile, key, value[key])
  if (!Array.isArray(value.repair_history) || value.repair_history.length > MAX_REPAIRS) fail('repair_history invalid')
  profile.repair_history = value.repair_history.map((raw, i) => {
    const field = `repair_history[${i}]`
    if (!isPlainObject(raw)) fail(field + ' must be an object')
    rejectUnknownKeys(raw, ['id', 'date', 'odometer', 'unit', 'description', 'parts', 'recorded_at'], field)
    if (!isUuid(raw.id)) fail(field + '.id must be a UUID')
    return { id: raw.id, ...parseRepairInput(raw, field), recorded_at: timestamp(raw.recorded_at, field + '.recorded_at') }
  })
  profile.created_at = timestamp(value.created_at, 'created_at')
  profile.updated_at = timestamp(value.updated_at, 'updated_at')
  return profile as Profile
}

function serialize(profile: Profile): string {
  const data = JSON.stringify({ version: 1, profile })
  if (Buffer.byteLength(data) > MAX_PROFILE_BYTES) fail(`Profile would exceed ${MAX_PROFILE_BYTES} bytes`)
  return data
}

export type ProfileSummary = Pick<Profile, 'id' | 'name' | 'category' | 'make' | 'model' | 'year' | 'updated_at'> & { active: boolean }

/** Profile store rooted at a private directory such as ~/.visionclaude/garage. */
export class GarageStore {
  constructor(private stateRoot: string, private uid: number | undefined = process.getuid?.(), private now: () => Date = () => new Date()) {}
  get directory() { return join(this.stateRoot, 'garage') }

  private checkDirectory(path: string) {
    const info = lstatSync(path)
    if (!info.isDirectory() || (info.mode & 0o077) !== 0 || (this.uid !== undefined && info.uid !== this.uid))
      fail('Garage storage is not a private directory owned by this user')
  }
  /** Returns false when the garage does not exist yet; throws when it exists but is untrusted. */
  private exists(): boolean {
    for (const path of [this.stateRoot, this.directory]) {
      try { this.checkDirectory(path) } catch (error: any) {
        if (error?.code === 'ENOENT') return false
        if (error instanceof GarageError) throw error
        fail('Garage storage unavailable')
      }
    }
    return true
  }
  private ensure() {
    for (const path of [this.stateRoot, this.directory]) {
      try { mkdirSync(path, { mode: 0o700 }) } catch (error: any) { if (error?.code !== 'EEXIST') fail('Garage storage unavailable') }
      try { this.checkDirectory(path) } catch (error) { if (error instanceof GarageError) throw error; fail('Garage storage unavailable') }
    }
  }
  private readPrivate(path: string, maxBytes: number): string | null {
    let info
    try { info = lstatSync(path) } catch (error: any) {
      if (error?.code === 'ENOENT') return null
      fail('Garage storage unavailable')
    }
    if (!info.isFile() || (info.mode & 0o077) !== 0 || (this.uid !== undefined && info.uid !== this.uid) || info.size > maxBytes)
      fail('Garage file is not a private regular file within size limits')
    const fd = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW)
    try { return readFileSync(fd, 'utf8') } finally { closeSync(fd) }
  }
  private writeAtomic(path: string, data: string) {
    const temporary = path + '.tmp'
    try { unlinkSync(temporary) } catch (error: any) { if (error?.code !== 'ENOENT') fail('Garage storage unavailable') }
    const fd = openSync(temporary, 'wx', 0o600)
    try {
      writeSync(fd, data)
      fsyncSync(fd)
    } finally { closeSync(fd) }
    renameSync(temporary, path)
    const dir = openSync(this.directory, constants.O_RDONLY)
    try { fsyncSync(dir) } finally { closeSync(dir) }
  }
  private profilePath(id: string) {
    if (!isUuid(id)) fail('id must be a lowercase UUID')
    return join(this.directory, id + '.json')
  }
  private parseFile(id: string, raw: string): Profile {
    let data: any
    try { data = JSON.parse(raw) } catch { fail(`Garage profile ${id} is corrupt`) }
    if (!isPlainObject(data) || data.version !== 1) fail(`Garage profile ${id} has an unsupported format`)
    let profile: Profile
    try { profile = parseProfile(data.profile) } catch { fail(`Garage profile ${id} is corrupt`) }
    if (profile.id !== id) fail(`Garage profile ${id} does not match its file name`)
    return profile
  }
  private ids(): string[] {
    if (!this.exists()) return []
    const entries = readdirSync(this.directory)
    if (entries.length > MAX_DIRECTORY_ENTRIES) fail('Garage directory has too many entries')
    const ids = entries.filter(name => /^[0-9a-f-]{36}\.json$/.test(name)).map(name => name.slice(0, 36)).filter(isUuid)
    if (ids.length > MAX_PROFILES) fail('Garage has too many profiles')
    return ids.sort()
  }

  get(id: string): Profile | null {
    const path = this.profilePath(id)
    if (!this.exists()) return null
    const raw = this.readPrivate(path, MAX_PROFILE_BYTES)
    return raw === null ? null : this.parseFile(id, raw)
  }
  /** Every profile; any untrusted file fails the whole listing closed. */
  all(): Profile[] { return this.ids().map(id => this.get(id)!).filter(Boolean) }

  activeId(): string | null {
    if (!this.exists()) return null
    const raw = this.readPrivate(join(this.directory, 'active.json'), MAX_ACTIVE_BYTES)
    if (raw === null) return null
    let data: any
    try { data = JSON.parse(raw) } catch { fail('Active profile marker is corrupt') }
    if (!isPlainObject(data) || data.version !== 1 || (data.id !== null && !isUuid(data.id))) fail('Active profile marker is corrupt')
    // A dangling marker (profile removed) reports no active profile rather than guessing another.
    return data.id !== null && this.get(data.id) ? data.id : null
  }
  setActive(id: string | null) {
    if (id !== null && !this.get(id)) fail('Profile not found')
    this.ensure()
    this.writeAtomic(join(this.directory, 'active.json'), JSON.stringify({ version: 1, id }))
  }

  list(): ProfileSummary[] {
    const active = this.activeId()
    return this.all()
      .sort((a, b) => b.updated_at.localeCompare(a.updated_at) || a.id.localeCompare(b.id))
      .map(p => ({ id: p.id, name: p.name, category: p.category, make: p.make, model: p.model, year: p.year, updated_at: p.updated_at, active: p.id === active }))
  }

  /**
   * Creates (no id) or patches (id) a profile. Present fields overwrite; null clears an optional field.
   * Repair history cannot be changed here.
   */
  upsert(fields: Record<string, unknown>): Profile {
    rejectUnknownKeys(fields, ['id', ...EDITABLE_FIELDS], 'arguments')
    const stamp = this.now().toISOString()
    let base: Record<string, unknown>
    if (fields.id === undefined) {
      if (fields.name === undefined || fields.category === undefined) fail('New profiles require name and category')
      if (this.ids().length >= MAX_PROFILES) fail(`Garage is limited to ${MAX_PROFILES} profiles`)
      base = { id: randomUUID(), identity: {}, repair_history: [], created_at: stamp }
    } else {
      if (!isUuid(fields.id)) fail('id must be a lowercase UUID')
      const existing = this.get(fields.id)
      if (!existing) fail('Profile not found')
      base = { ...existing }
    }
    for (const key of EDITABLE_FIELDS) {
      if (!(key in fields)) continue
      const value = fields[key]
      if (value === null) {
        if (!(CLEARABLE_FIELDS as readonly string[]).includes(key)) fail(`${key} cannot be cleared`)
        if (key === 'identity') base.identity = {}
        else delete base[key]
      } else if (key === 'identity') {
        // Identity merges per field so adding a serial cannot silently drop a VIN; null clears one field.
        if (!isPlainObject(value)) fail('identity must be an object')
        rejectUnknownKeys(value, IDENTITY_FIELDS, 'identity')
        const merged: Record<string, unknown> = { ...(base.identity as Identity) }
        for (const sub of IDENTITY_FIELDS) {
          if (value[sub] === null) delete merged[sub]
          else if (value[sub] !== undefined) merged[sub] = value[sub]
        }
        base.identity = parseIdentity(merged)
      } else if (value !== undefined) applyField(base, key, value)
    }
    base.updated_at = stamp
    const profile = parseProfile(base)
    this.ensure()
    this.writeAtomic(this.profilePath(profile.id), serialize(profile))
    return profile
  }

  addRepair(id: string, input: Record<string, unknown>): { profile: Profile; entry: RepairEntry } {
    rejectUnknownKeys(input, ['date', 'odometer', 'unit', 'description', 'parts'], 'repair')
    const existing = this.get(id)
    if (!existing) fail('Profile not found')
    if (existing.repair_history.length >= MAX_REPAIRS) fail(`Repair history is limited to ${MAX_REPAIRS} entries`)
    const stamp = this.now().toISOString()
    const entry: RepairEntry = { id: randomUUID(), ...parseRepairInput(input), recorded_at: stamp }
    const profile = parseProfile({ ...existing, repair_history: [...existing.repair_history, entry], updated_at: stamp })
    this.writeAtomic(this.profilePath(id), serialize(profile))
    return { profile, entry }
  }

  /**
   * Deletes a profile. Consequential: deliberately NOT exposed as an MCP tool. Reserved for a
   * future Android flow that obtains explicit user confirmation.
   */
  delete(id: string): boolean {
    const path = this.profilePath(id)
    if (!this.get(id)) return false
    const wasActive = this.activeId() === id
    unlinkSync(path)
    const dir = openSync(this.directory, constants.O_RDONLY)
    try { fsyncSync(dir) } finally { closeSync(dir) }
    if (wasActive) this.setActive(null)
    return true
  }
}

/** Unregistered by design: see GarageStore.delete. */
export function garage_delete(store: GarageStore, id: string): boolean { return store.delete(id) }
