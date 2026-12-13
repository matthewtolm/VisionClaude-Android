import { test, expect, beforeEach, afterEach } from 'bun:test'
import { mkdtempSync, rmSync, mkdirSync, writeFileSync, chmodSync, statSync, readdirSync, readFileSync, symlinkSync, existsSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { GarageStore, garage_delete, MAX_PROFILES, MAX_REPAIRS, parseProfile } from './garage'
import { GARAGE_TOOLS, handleGarageTool } from './garage_tools'

let home = ''
let root = ''
let store: GarageStore
beforeEach(() => {
  home = mkdtempSync(join(tmpdir(), 'vc-garage-'))
  root = join(home, '.visionclaude')
  store = new GarageStore(root)
})
afterEach(() => rmSync(home, { recursive: true, force: true }))

const truck = { name: 'Work truck', category: 'commercial_truck', identity: { vin: { value: '1m8gdm9a-xkp042788', source: 'camera_observed' } }, make: { value: 'Example', source: 'user' }, year: { value: 2019, source: 'document' }, fuel: { value: 'diesel', source: 'user' } }
const call = (name: string, args?: unknown) => handleGarageTool(store, name, args)!
const body = (result: any) => JSON.parse(result.content[0].text)

test('empty garage lists nothing and creates no files', () => {
  expect(store.list()).toEqual([])
  expect(store.activeId()).toBeNull()
  expect(existsSync(root)).toBe(false)
})

test('create stores a private, normalised, minimal profile', () => {
  const minimal = store.upsert({ name: '  Old tractor ', category: 'agriculture' })
  expect(minimal).toMatchObject({ name: 'Old tractor', category: 'agriculture', identity: {}, repair_history: [] })
  expect(minimal.make).toBeUndefined()
  expect(minimal.year).toBeUndefined()
  const profile = store.upsert(truck)
  expect(profile.identity.vin).toEqual({ value: '1M8GDM9AXKP042788', source: 'camera_observed' })
  expect(statSync(root).mode & 0o777).toBe(0o700)
  expect(statSync(store.directory).mode & 0o777).toBe(0o700)
  const file = join(store.directory, profile.id + '.json')
  expect(statSync(file).mode & 0o777).toBe(0o600)
  expect(readdirSync(store.directory).some(n => n.endsWith('.tmp'))).toBe(false)
  expect(store.get(profile.id)).toEqual(profile)
  expect(store.list().map(p => p.id).sort()).toEqual([minimal.id, profile.id].sort())
})

test('patch semantics: overwrite, null clears, identity merges per field', () => {
  const created = store.upsert(truck)
  const updated = store.upsert({ id: created.id, identity: { serial: { value: 'SN-1', source: 'document' } }, make: null, notes: 'Line one\nLine two' })
  expect(updated.identity.vin?.value).toBe('1M8GDM9AXKP042788')
  expect(updated.identity.serial).toEqual({ value: 'SN-1', source: 'document' })
  expect(updated.make).toBeUndefined()
  expect(updated.created_at).toBe(created.created_at)
  const cleared = store.upsert({ id: created.id, identity: { vin: null } })
  expect(cleared.identity).toEqual({ serial: { value: 'SN-1', source: 'document' } })
  expect(() => store.upsert({ id: created.id, name: null })).toThrow('cannot be cleared')
  expect(() => store.upsert({ id: created.id, repair_history: [] })).toThrow('Unknown field')
})

test('strict validation of profile fields', () => {
  const bad: unknown[] = [
    { category: 'passenger' },
    { name: 'x' },
    { name: '', category: 'passenger' },
    { name: 'x'.repeat(65), category: 'passenger' },
    { name: 'a\u0007b', category: 'passenger' },
    { name: 'x', category: 'spaceship' },
    { name: 'x', category: 'passenger', identity: { vin: { value: '124379N512345', source: 'user' } } },
    { name: 'x', category: 'passenger', identity: { vin: { value: '1M8GDM9AXKP04278O', source: 'user' } } },
    { name: 'x', category: 'passenger', identity: { vin: '1M8GDM9AXKP042788' } },
    { name: 'x', category: 'passenger', identity: { vin: { value: '1M8GDM9AXKP042788', source: 'guessed' } } },
    { name: 'x', category: 'passenger', identity: { plate: { value: 'ABC', source: 'user' } } },
    { name: 'x', category: 'passenger', make: 'Ford' },
    { name: 'x', category: 'passenger', make: { value: 'Ford', source: 'user', extra: 1 } },
    { name: 'x', category: 'passenger', year: { value: 1700, source: 'user' } },
    { name: 'x', category: 'passenger', year: { value: 2019.5, source: 'user' } },
    { name: 'x', category: 'passenger', fuel: { value: 'coal', source: 'user' } },
    { name: 'x', category: 'passenger', modifications: Array(51).fill('m') },
    { name: 'x', category: 'passenger', modifications: ['ok', 7] },
    { name: 'x', category: 'passenger', notes: 'n'.repeat(8001) },
    { name: 'x', category: 'passenger', colour: 'red' },
    { id: 'not-a-uuid', name: 'x' },
    { id: '00000000-0000-4000-8000-000000000000', name: 'x' },
  ]
  for (const args of bad) expect(() => store.upsert(args as any)).toThrow()
  expect(existsSync(store.directory) ? readdirSync(store.directory) : []).toEqual([])
  // A non-17-character serial is fine as a serial or manual identity.
  const classic = store.upsert({ name: 'Classic', category: 'passenger', identity: { serial: { value: '124379N512345', source: 'document' }, manual_identity: { value: 'Pre-1981 body tag', source: 'camera_observed' } }, year: { value: 1969, source: 'decoded' } })
  expect(classic.identity.serial?.value).toBe('124379N512345')
})

test('repair history is validated, bounded and append-only', () => {
  const { id } = store.upsert(truck)
  const { entry } = store.addRepair(id, { date: '2026-11-30', odometer: 412000, unit: 'km', description: 'Replaced fuel filter', parts: ['FF-123'] })
  expect(entry).toMatchObject({ date: '2026-11-30', odometer: 412000, unit: 'km', parts: ['FF-123'] })
  store.addRepair(id, { date: '2026-12-01', description: 'Inspection, no odometer' })
  expect(store.get(id)!.repair_history.length).toBe(2)
  for (const bad of [
    { date: '2026-02-30', description: 'x' },
    { date: '26-01-01', description: 'x' },
    { date: '2026-01-01', description: '' },
    { date: '2026-01-01', description: 'x', odometer: 5 },
    { date: '2026-01-01', description: 'x', unit: 'km' },
    { date: '2026-01-01', description: 'x', odometer: -1, unit: 'km' },
    { date: '2026-01-01', description: 'x', odometer: 5, unit: 'furlongs' },
    { date: '2026-01-01', description: 'x', parts: 'FF-123' },
    { date: '2026-01-01', description: 'x', extra: true },
  ]) expect(() => store.addRepair(id, bad as any)).toThrow()
  expect(() => store.addRepair('00000000-0000-4000-8000-000000000000', { date: '2026-01-01', description: 'x' })).toThrow('not found')
})

test('repair count and 64 KiB profile size are capped', () => {
  const { id } = store.upsert({ name: 'Big', category: 'industrial' })
  const long = 'd'.repeat(1500)
  let error: any = null
  for (let i = 0; i < MAX_REPAIRS + 1 && !error; i++) {
    try { store.addRepair(id, { date: '2026-01-01', description: long }) } catch (caught) { error = caught }
  }
  expect(String(error?.message)).toContain('65536 bytes')
  // The stored file is still the last valid version.
  expect(statSync(join(store.directory, id + '.json')).size).toBeLessThanOrEqual(65536)
  expect(store.get(id)!.repair_history.length).toBeGreaterThan(0)

  const small = store.upsert({ name: 'Small', category: 'other' })
  for (let i = 0; i < MAX_REPAIRS; i++) store.addRepair(small.id, { date: '2026-01-01', description: 'x' })
  expect(() => store.addRepair(small.id, { date: '2026-01-01', description: 'x' })).toThrow('limited to 200')
})

test('profile count is capped at 500', () => {
  mkdirSync(store.directory, { recursive: true, mode: 0o700 })
  chmodSync(root, 0o700)
  const template = store.upsert({ name: 'seed', category: 'other' })
  const raw = readFileSync(join(store.directory, template.id + '.json'), 'utf8')
  for (let i = 1; i < MAX_PROFILES; i++) {
    const id = `00000000-0000-4000-8000-${String(i).padStart(12, '0')}`
    writeFileSync(join(store.directory, id + '.json'), raw.replace(template.id, id), { mode: 0o600 })
  }
  expect(store.list().length).toBe(MAX_PROFILES)
  expect(() => store.upsert({ name: 'one too many', category: 'other' })).toThrow('limited to 500')
})

test('active profile: set, clear, dangling marker and delete', () => {
  const a = store.upsert(truck)
  const b = store.upsert({ name: 'Bike', category: 'motorcycle' })
  store.setActive(a.id)
  expect(store.activeId()).toBe(a.id)
  expect(statSync(join(store.directory, 'active.json')).mode & 0o777).toBe(0o600)
  expect(store.list().find(p => p.active)?.id).toBe(a.id)
  expect(() => store.setActive('00000000-0000-4000-8000-000000000000')).toThrow('not found')
  store.setActive(b.id)
  expect(garage_delete(store, b.id)).toBe(true)
  expect(store.activeId()).toBeNull()
  expect(garage_delete(store, b.id)).toBe(false)
  store.setActive(null)
  expect(store.activeId()).toBeNull()
})

test('corrupt, foreign or insecure files fail closed', () => {
  const { id } = store.upsert(truck)
  const file = join(store.directory, id + '.json')
  const good = readFileSync(file, 'utf8')

  writeFileSync(file, 'not json')
  expect(() => store.list()).toThrow('corrupt')
  expect(() => store.get(id)).toThrow('corrupt')
  writeFileSync(file, JSON.stringify({ version: 2, profile: JSON.parse(good).profile }))
  expect(() => store.get(id)).toThrow('unsupported')
  const tampered = JSON.parse(good)
  tampered.profile.category = 'spaceship'
  writeFileSync(file, JSON.stringify(tampered))
  expect(() => store.get(id)).toThrow('corrupt')
  writeFileSync(file, good.replace(id, '00000000-0000-4000-8000-000000000000'))
  expect(() => store.get(id)).toThrow('does not match')

  writeFileSync(file, good)
  chmodSync(file, 0o644)
  expect(() => store.get(id)).toThrow('private regular file')
  chmodSync(file, 0o600)
  writeFileSync(file, good + ' '.repeat(70000))
  expect(() => store.get(id)).toThrow('size limits')
  writeFileSync(file, good)
  expect(store.get(id)!.id).toBe(id)

  writeFileSync(join(store.directory, 'active.json'), '{', { mode: 0o600 })
  expect(() => store.activeId()).toThrow('corrupt')
  writeFileSync(join(store.directory, 'active.json'), JSON.stringify({ version: 1, id: 'x' }))
  expect(() => store.activeId()).toThrow('corrupt')
  rmSync(join(store.directory, 'active.json'))

  chmodSync(store.directory, 0o755)
  expect(() => store.list()).toThrow('private directory')
  expect(() => store.upsert({ name: 'x', category: 'other' })).toThrow('private directory')
  chmodSync(store.directory, 0o700)
  chmodSync(root, 0o750)
  expect(() => store.list()).toThrow('private directory')
  chmodSync(root, 0o700)
})

test('symlinked profile files and directories are refused', () => {
  const { id } = store.upsert(truck)
  const file = join(store.directory, id + '.json')
  const elsewhere = join(home, 'elsewhere.json')
  writeFileSync(elsewhere, readFileSync(file), { mode: 0o600 })
  rmSync(file)
  symlinkSync(elsewhere, file)
  expect(() => store.get(id)).toThrow('private regular file')

  const other = mkdtempSync(join(tmpdir(), 'vc-garage-link-'))
  try {
    const linkedRoot = join(other, '.visionclaude')
    mkdirSync(join(other, 'real'), { mode: 0o700 })
    symlinkSync(join(other, 'real'), linkedRoot)
    expect(() => new GarageStore(linkedRoot).upsert({ name: 'x', category: 'other' })).toThrow('private directory')
  } finally { rmSync(other, { recursive: true, force: true }) }
})

test('stale temporary file from an interrupted write is replaced, never read', () => {
  const { id } = store.upsert(truck)
  writeFileSync(join(store.directory, id + '.json.tmp'), 'partial', { mode: 0o600 })
  expect(store.list().length).toBe(1)
  store.upsert({ id, notes: 'after crash' })
  expect(existsSync(join(store.directory, id + '.json.tmp'))).toBe(false)
  expect(store.get(id)!.notes).toBe('after crash')
})

test('parseProfile rejects prototype tricks and unknown keys', () => {
  expect(() => parseProfile(JSON.parse('{"__proto__":{"x":1}}'))).toThrow()
  expect(() => parseProfile([])).toThrow()
})

// ---- MCP tool layer ----

test('tool list exposes the six tools and no deletion', () => {
  const names = GARAGE_TOOLS.map(t => t.name)
  expect(names).toEqual(['garage_list', 'garage_get', 'garage_upsert', 'garage_set_active', 'garage_add_repair', 'vin_inspect'])
  expect(names.some(n => n.includes('delete'))).toBe(false)
  for (const tool of GARAGE_TOOLS) expect(tool.inputSchema.type).toBe('object')
  expect(handleGarageTool(store, 'reply', {})).toBeNull()
  expect(handleGarageTool(store, 'garage_delete', { id: '00000000-0000-4000-8000-000000000000' })).toBeNull()
})

test('tools round-trip a profile and report the active one', () => {
  const created = body(call('garage_upsert', truck)).profile
  expect(call('garage_get', {}).isError).toBe(true)
  expect(call('garage_set_active', { id: created.id }).isError).toBeUndefined()
  const fetched = body(call('garage_get', {}))
  expect(fetched.active).toBe(true)
  expect(fetched.vin_inspection).toMatchObject({ kind: 'vin17', check_digit: { status: 'match' }, model_year: { candidates: [1989, 2019] } })
  const repair = body(call('garage_add_repair', { id: created.id, date: '2026-12-01', odometer: 10, unit: 'hours', description: 'Oil change' }))
  expect(repair.entry.unit).toBe('hours')
  expect(body(call('garage_list')).profiles[0]).toMatchObject({ id: created.id, active: true })
  expect(body(call('vin_inspect', { identifier: '124379N512345' })).kind).toBe('manual')
  expect(call('garage_set_active', { id: null }).isError).toBeUndefined()
})

test('tools reject bad arguments with short isError messages', () => {
  const { id } = store.upsert(truck)
  const cases: [string, unknown][] = [
    ['garage_list', { extra: 1 }],
    ['garage_list', []],
    ['garage_list', 'text'],
    ['garage_get', { id: 'x' }],
    ['garage_get', { id: '00000000-0000-4000-8000-000000000000' }],
    ['garage_get', { id, verbose: true }],
    ['garage_upsert', { name: 'x' }],
    ['garage_upsert', { name: 'x', category: 'passenger', notes: 'n'.repeat(80000) }],
    ['garage_set_active', {}],
    ['garage_set_active', { id: 5 }],
    ['garage_add_repair', { date: '2026-01-01', description: 'x' }],
    ['garage_add_repair', { id, date: 'yesterday', description: 'x' }],
    ['vin_inspect', {}],
    ['vin_inspect', { identifier: 17 }],
    ['vin_inspect', { identifier: 'A'.repeat(65) }],
    ['vin_inspect', { identifier: '  ' }],
    ['vin_inspect', { identifier: '1M8GDM9AXKP042788', extra: 1 }],
  ]
  for (const [name, args] of cases) {
    const result = call(name, args)
    expect(result.isError).toBe(true)
    expect(result.content[0].text.length).toBeLessThan(200)
  }
})

test('storage failure is reported as an error, not thrown', () => {
  store.upsert(truck)
  chmodSync(store.directory, 0o755)
  const result = call('garage_list')
  expect(result.isError).toBe(true)
  expect(result.content[0].text).toContain('private directory')
  chmodSync(store.directory, 0o700)
})
