// End-to-end: real server.ts process; parts_report called over MCP stdio exactly as Claude Code would,
// linked to a real Android message posted over HTTP, then read back through the loopback /parts routes.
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
  await rpc('initialize', { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'parts-integration-test', version: '1' } })
  send({ jsonrpc: '2.0', method: 'notifications/initialized' })
}
async function stopChannel() { if (child) { child.kill(); await child.exited; child = null } }
async function health(): Promise<any> {
  return (await fetch(`http://127.0.0.1:${port}/health`, { headers: { Authorization: 'Bearer ' + TOKEN } })).json()
}

beforeEach(async () => {
  home = mkdtempSync(join(tmpdir(), 'vc-parts-int-'))
  mkdirSync(join(home, '.visionclaude'), { mode: 0o700 })
  port = await freePort()
})
afterEach(async () => {
  await stopChannel()
  rmSync(home, { recursive: true, force: true })
})

const auth = { Authorization: 'Bearer ' + TOKEN }
async function postMessage(): Promise<string> {
  const response = await fetch(`http://127.0.0.1:${port}/message`, { method: 'POST', headers: { ...auth, 'Content-Type': 'application/json' },
    body: JSON.stringify({ text: 'find this part for sale' }) })
  expect(response.status).toBe(202)
  return ((await response.json()) as any).id
}
function report(messageId: string, overrides: Record<string, unknown> = {}) {
  return {
    message_id: messageId,
    query: { markings: [{ text: '0280158117', uncertain_characters: [] }], part_numbers: ['0280158117'], manufacturer: 'Bosch', barcode: null, description: null, garage_profile_id: null },
    results: [{ group: 'exact_match', title: 'Bosch injector 0280158117', merchant: 'Example Parts', url: 'https://shop.example.com/p/1',
      price: { amount: '89.50', currency: 'USD' }, condition: 'new', shipping: null, availability: 'In stock',
      checked_at: new Date().toISOString(), match_evidence: 'Part number matches', uncertainty: 'None identified' }],
    notes: null, ...overrides,
  }
}

async function waitInitialized() {
  const end = Date.now() + 8000
  while (Date.now() < end) {
    if ((await health()).mcp_initialized) return
    await Bun.sleep(25)
  }
  throw new Error('Channel not initialized')
}

test('parts_report is listed and has a strict schema', async () => {
  await startChannel()
  const { result } = await rpc('tools/list', {})
  const tool = result.tools.find((t: any) => t.name === 'parts_report')
  expect(tool.inputSchema.required).toEqual(['message_id', 'query', 'results', 'notes'])
  expect(tool.inputSchema.properties.results.maxItems).toBe(30)
  expect(result.tools.some((t: any) => t.name.startsWith('parts_') && t.name !== 'parts_report')).toBe(false)
}, 20000)

test('parts_report links to a live message, persists privately and is served over HTTP', async () => {
  await startChannel()
  await waitInitialized()
  const messageId = await postMessage()
  await waitFor(() => messages.find(m => m.method === 'notifications/claude/channel' && m.params.meta.message_id === messageId))

  expect((await tool('parts_report', report('00000000-0000-4000-8000-000000000000'))).isError).toBe(true)
  const bad = report(messageId)
  ;(bad.results as any)[0].url = 'https://169.254.169.254/latest/meta-data'
  expect((await tool('parts_report', bad)).isError).toBe(true)

  const stored = await tool('parts_report', report(messageId))
  expect(stored.isError).toBeUndefined()
  const { set_id } = data(stored)
  expect((await tool('parts_report', report(messageId))).isError).toBe(true)

  const file = join(home, '.visionclaude', 'parts', set_id + '.json')
  expect(statSync(file).mode & 0o777).toBe(0o600)
  expect(statSync(join(home, '.visionclaude', 'parts')).mode & 0o777).toBe(0o700)
  expect(JSON.parse(readFileSync(file, 'utf8')).set.message_id).toBe(messageId)

  const list: any = await (await fetch(`http://127.0.0.1:${port}/parts`, { headers: auth })).json()
  expect(list.sets.map((s: any) => s.id)).toEqual([set_id])
  expect((await fetch(`http://127.0.0.1:${port}/parts`)).status).toBe(401)

  // Reply still works afterwards; the report did not consume the reply slot.
  expect((await tool('reply', { message_id: messageId, text: 'Found one exact match.' })).isError).toBeUndefined()

  await stopChannel()
  await startChannel()
  const full: any = await (await fetch(`http://127.0.0.1:${port}/parts/${set_id}`, { headers: auth })).json()
  expect(full.set.results[0]).toMatchObject({ url: 'https://shop.example.com/p/1', source: 'claude_web_research', verified_by_app: false })
  const deleted = await fetch(`http://127.0.0.1:${port}/parts/${set_id}?confirm=true`, { method: 'DELETE', headers: auth })
  expect(await deleted.json()).toEqual({ deleted: true })
}, 30000)
