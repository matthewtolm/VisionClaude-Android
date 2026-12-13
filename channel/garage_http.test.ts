import { test, expect, beforeEach, afterEach } from 'bun:test'
import { mkdtempSync, rmSync, mkdirSync, writeFileSync, chmodSync, readdirSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { GarageStore } from './garage'
import { handleGarageHttp } from './garage_http'

let base = ''
let root = ''
let store: GarageStore
beforeEach(() => {
  base = mkdtempSync(join(tmpdir(), 'vc-garage-http-'))
  root = join(base, '.visionclaude')
  mkdirSync(root, { mode: 0o700 })
  store = new GarageStore(root)
})
afterEach(() => rmSync(base, { recursive: true, force: true }))

const call = (method: string, path: string, body?: string) =>
  handleGarageHttp(store, new Request('http://127.0.0.1' + path, { method, body }))

function create(name = 'Truck') {
  return store.upsert({ name, category: 'commercial_truck', identity: { vin: { value: '1M8GDM9AXKP042788', source: 'user' } } })
}

test('ignores unrelated paths', async () => {
  expect(await call('GET', '/health')).toBeNull()
  expect(await call('GET', '/garageX')).toBeNull()
})

test('lists profiles with the active id', async () => {
  let response = (await call('GET', '/garage'))!
  expect(response.status).toBe(200)
  expect(response.headers.get('cache-control')).toBe('no-store')
  expect(await response.json()).toEqual({ profiles: [], active_id: null })
  const profile = create()
  store.setActive(profile.id)
  response = (await call('GET', '/garage'))!
  const data: any = await response.json()
  expect(data.active_id).toBe(profile.id)
  expect(data.profiles).toHaveLength(1)
  expect(data.profiles[0]).toMatchObject({ id: profile.id, name: 'Truck', active: true })
})

test('gets one profile with a VIN inspection', async () => {
  const profile = create()
  const response = (await call('GET', '/garage/' + profile.id))!
  expect(response.status).toBe(200)
  const data: any = await response.json()
  expect(data.profile.id).toBe(profile.id)
  expect(data.active).toBe(false)
  expect(data.vin_inspection).toMatchObject({ kind: 'vin17', check_digit: { status: 'match' } })
  expect((await call('GET', '/garage/00000000-0000-4000-8000-000000000000'))!.status).toBe(404)
  expect((await call('GET', '/garage/not-a-uuid'))!.status).toBe(404)
  // URL parsing normalises dot segments, so traversal never reaches the garage routes.
  expect(await call('GET', '/garage/../active.json')).toBeNull()
  expect((await call('GET', '/garage/%2e%2e%2factive.json'))!.status).toBe(404)
})

test('sets and clears the active profile with strict bodies', async () => {
  const profile = create()
  let response = (await call('POST', '/garage/active', JSON.stringify({ id: profile.id })))!
  expect(response.status).toBe(200)
  expect(await response.json()).toEqual({ active_id: profile.id })
  expect(store.activeId()).toBe(profile.id)
  expect((await call('POST', '/garage/active', JSON.stringify({ id: null })))!.status).toBe(200)
  expect(store.activeId()).toBeNull()
  for (const body of ['nope', '[]', '{}', '{"id":5}', '{"id":"x"}', JSON.stringify({ id: profile.id, extra: 1 })])
    expect((await call('POST', '/garage/active', body))!.status).toBeOneOf([400, 422])
  expect((await call('POST', '/garage/active', JSON.stringify({ id: '00000000-0000-4000-8000-000000000000' })))!.status).toBe(404)
  expect((await call('POST', '/garage/active', 'x'.repeat(2000)))!.status).toBe(413)
})

test('deletion requires explicit confirmation', async () => {
  const profile = create()
  store.setActive(profile.id)
  expect((await call('DELETE', '/garage/' + profile.id))!.status).toBe(422)
  expect((await call('DELETE', '/garage/' + profile.id + '?confirm=1'))!.status).toBe(422)
  expect(store.get(profile.id)).not.toBeNull()
  const response = (await call('DELETE', '/garage/' + profile.id + '?confirm=true'))!
  expect(response.status).toBe(200)
  expect(await response.json()).toEqual({ deleted: true })
  expect(store.get(profile.id)).toBeNull()
  expect(store.activeId()).toBeNull()
  expect((await call('DELETE', '/garage/' + profile.id + '?confirm=true'))!.status).toBe(404)
})

test('unsupported methods are rejected', async () => {
  const profile = create()
  expect((await call('PUT', '/garage/' + profile.id, '{}'))!.status).toBe(405)
  expect((await call('POST', '/garage'))!.status).toBe(405)
})

test('corrupt or insecure storage fails closed with 503', async () => {
  const profile = create()
  const directory = join(root, 'garage')
  const file = readdirSync(directory).find(f => f.startsWith(profile.id))!
  writeFileSync(join(directory, file), 'corrupt')
  expect((await call('GET', '/garage'))!.status).toBe(503)
  expect((await call('GET', '/garage/' + profile.id))!.status).toBe(503)
  rmSync(join(directory, file))
  chmodSync(directory, 0o755)
  expect((await call('GET', '/garage'))!.status).toBe(503)
})
