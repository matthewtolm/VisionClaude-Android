// End-to-end: real server.ts process; garage tools called over MCP stdio exactly as Claude Code would.
// No Claude account is involved; the test plays the MCP client role.
import { test, expect, beforeEach, afterEach } from 'bun:test'
import { mkdtempSync, rmSync, mkdirSync, statSync, readFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import type { Subprocess } from 'bun'

const TOKEN = 't'.repeat(40)
let home = ''
let port = 0
let child: Subprocess<'pipe', 'pipe', 'inherit'> | null = null
let messages: any[] = []
let nextId = 10

async function freePort(): Promise<number> {
  const server = Bun.serve({ hostname: '127.0.0.1', port: 0, fetch: () => new Response() })
  const value = server.port
  server.stop(true)
  return value
}
async function waitFor<T>(check: () => T | undefined, timeout = 8000): Promise<T> {
  const end = Date.now() + timeout
  while (Date.now() < end) {
    const value = check()
    if (value !== undefined) return value
    await Bun.sleep(25)
  }
  throw new Error('Timed out')
}
function send(message: object) { child!.stdin.write(JSON.stringify(message) + '\n'); child!.stdin.flush() }
async function rpc(method: string, params: object): Promise<any> {
  const id = nextId++
  send({ jsonrpc: '2.0', id, method, params })
  return waitFor(() => messages.find(m => m.id === id))
}
async function tool(name: string, args: object): Promise<any> {
  const response = await rpc('tools/call', { name, arguments: args })
  return response.result
}
const data = (result: any) => JSON.parse(result.content[0].text)

async function startChannel() {
  messages = []
  child = Bun.spawn(['bun', join(import.meta.dir, 'server.ts')], {
    env: { PATH: process.env.PATH ?? '', HOME: home, VISIONCLAUDE_CHANNEL_TOKEN: TOKEN, VISIONCLAUDE_CHANNEL_PORT: String(port) },
    stdin: 'pipe', stdout: 'pipe', stderr: 'inherit',
  })
  ;(async () => {
    const decoder = new TextDecoder()
    let buffer = ''
    for await (const chunk of child!.stdout) {
      buffer += decoder.decode(chunk)
      let newline
      while ((newline = buffer.indexOf('\n')) >= 0) {
        const line = buffer.slice(0, newline).trim()
        buffer = buffer.slice(newline + 1)
        if (line) messages.push(JSON.parse(line))
      }
    }
  })()
  await rpc('initialize', { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'garage-integration-test', version: '1' } })
  send({ jsonrpc: '2.0', method: 'notifications/initialized' })
}
async function stopChannel() { if (child) { child.kill(); await child.exited; child = null } }
async function health(): Promise<any> {
  return (await fetch(`http://127.0.0.1:${port}/health`, { headers: { Authorization: 'Bearer ' + TOKEN } })).json()
}

beforeEach(async () => {
  home = mkdtempSync(join(tmpdir(), 'vc-garage-int-'))
  mkdirSync(join(home, '.visionclaude'), { mode: 0o700 })
  port = await freePort()
})
afterEach(async () => {
  await stopChannel()
  rmSync(home, { recursive: true, force: true })
})

test('garage tools are listed alongside reply/get_image, without deletion', async () => {
  await startChannel()
  const { result } = await rpc('tools/list', {})
  const names = result.tools.map((t: any) => t.name)
  expect(names).toEqual(['reply', 'get_image', 'garage_list', 'garage_get', 'garage_upsert', 'garage_set_active', 'garage_add_repair', 'vin_inspect', 'vin_decode', 'parts_report', 'doc_list', 'doc_search', 'doc_read_pages', 'doc_page_image'])
  expect(names.some((n: string) => n.includes('delete'))).toBe(false)
}, 20000)

test('profiles persist across restart, and garage calls do not consume the request budget', async () => {
  await startChannel()
  const inspected = data(await tool('vin_inspect', { identifier: '1M8GDM9AXKP042788' }))
  expect(inspected).toMatchObject({ kind: 'vin17', check_digit: { status: 'match' }, model_year: { code: 'K', candidates: [1989, 2019] } })

  const created = await tool('garage_upsert', { name: 'Combine', category: 'agriculture', identity: { serial: { value: 'ABC123', source: 'camera_observed' } }, fuel: { value: 'diesel', source: 'user' } })
  expect(created.isError).toBeUndefined()
  const { id } = data(created).profile
  expect((await tool('garage_set_active', { id })).isError).toBeUndefined()
  expect((await tool('garage_add_repair', { id, date: '2026-12-10', odometer: 1520.5, unit: 'hours', description: 'Replaced belt' })).isError).toBeUndefined()

  const file = join(home, '.visionclaude', 'garage', id + '.json')
  expect(statSync(file).mode & 0o777).toBe(0o600)
  expect(statSync(join(home, '.visionclaude', 'garage')).mode & 0o777).toBe(0o700)
  expect(JSON.parse(readFileSync(file, 'utf8')).profile.repair_history.length).toBe(1)
  expect((await health()).local_budget.windows.every((w: any) => w.requests === 0)).toBe(true)

  await stopChannel()
  await startChannel()
  const active = data(await tool('garage_get', {}))
  expect(active).toMatchObject({ active: true, profile: { id, name: 'Combine', fuel: { value: 'diesel', source: 'user' } }, vin_inspection: null })
  expect(active.profile.repair_history[0]).toMatchObject({ odometer: 1520.5, unit: 'hours' })
}, 30000)

test('bad arguments and unknown tools return isError over MCP', async () => {
  await startChannel()
  for (const [name, args] of [
    ['garage_upsert', { name: 'x', category: 'hovercraft' }],
    ['garage_get', { id: '../../etc/passwd' }],
    ['garage_set_active', { id: '00000000-0000-4000-8000-000000000000' }],
    ['garage_add_repair', { id: '00000000-0000-4000-8000-000000000000', date: '2026-12-10', description: 'x' }],
    ['vin_inspect', { identifier: 'x'.repeat(100) }],
    ['garage_delete', { id: '00000000-0000-4000-8000-000000000000' }],
  ] as const) {
    const result = await tool(name, args)
    expect(result.isError).toBe(true)
  }
}, 20000)
