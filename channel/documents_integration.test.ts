// End-to-end: real server.ts over MCP stdio, talking to a fake loopback media gateway.
// Verifies tool listing, the token sent to the gateway, and that page images are admitted from the
// persistent request ledger. No Claude account and no real PDF worker are involved.
import { test, expect, beforeEach, afterEach } from 'bun:test'
import { mkdtempSync, rmSync, mkdirSync, readFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import type { Subprocess } from 'bun'

const TOKEN = 't'.repeat(40)
const DOC = '0b6f0a52-5a7e-4a43-9a52-0a1b2c3d4e5f'
const JPEG = Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0, 16, 74, 70, 73, 70])
let home = ''
let child: Subprocess<'pipe', 'pipe', 'inherit'> | null = null
let gateway: ReturnType<typeof Bun.serve> | null = null
let gatewayCalls: { path: string; auth: string }[] = []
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
  return (await rpc('tools/call', { name, arguments: args })).result
}

async function startChannel(mediaPort: number) {
  messages = []
  child = Bun.spawn(['bun', join(import.meta.dir, 'server.ts')], {
    env: { PATH: process.env.PATH ?? '', HOME: home, VISIONCLAUDE_CHANNEL_TOKEN: TOKEN,
      VISIONCLAUDE_CHANNEL_PORT: String(await freePort()), VISIONCLAUDE_MEDIA_PORT: String(mediaPort) },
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
  await rpc('initialize', { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'documents-integration-test', version: '1' } })
  send({ jsonrpc: '2.0', method: 'notifications/initialized' })
}

beforeEach(() => {
  home = mkdtempSync(join(tmpdir(), 'vc-docs-int-'))
  mkdirSync(join(home, '.visionclaude'), { mode: 0o700 })
  gatewayCalls = []
  gateway = Bun.serve({ hostname: '127.0.0.1', port: 0, fetch(req) {
    const url = new URL(req.url)
    gatewayCalls.push({ path: url.pathname + url.search, auth: req.headers.get('authorization') ?? '' })
    if (url.pathname === '/internal/documents')
      return Response.json({ documents: [{ id: DOC, title: 'Shop manual', revision: 'B', status: 'ready', pages_total: 3 }] })
    if (url.pathname === '/internal/documents/search')
      return Response.json({ results: [{ id: DOC, title: 'Shop manual', revision: 'B', page: 2, snippet: '[torque] 45 Nm' }], documents_searched: 1 })
    if (url.pathname.endsWith('/image')) return new Response(JPEG, { headers: { 'Content-Type': 'image/jpeg' } })
    return new Response(null, { status: 404 })
  } })
})
afterEach(async () => {
  if (child) { child.kill(); await child.exited; child = null }
  gateway?.stop(true)
  rmSync(home, { recursive: true, force: true })
})

test('document tools reach the loopback gateway and page images use the persistent ledger', async () => {
  await startChannel(gateway!.port)
  const names = (await rpc('tools/list', {})).result.tools.map((t: any) => t.name)
  expect(names.filter((n: string) => n.startsWith('doc_'))).toEqual(['doc_list', 'doc_search', 'doc_read_pages', 'doc_page_image'])

  const listed = await tool('doc_list', {})
  expect(JSON.parse(listed.content[0].text).documents[0].title).toBe('Shop manual')
  const found = await tool('doc_search', { query: 'torque' })
  expect(JSON.parse(found.content[0].text).results[0].page).toBe(2)
  expect(gatewayCalls.every(c => c.auth === 'Bearer ' + TOKEN)).toBe(true)

  const ledger = join(home, '.visionclaude', 'request-ledger.json')
  for (const page of [1, 2]) {
    const image = await tool('doc_page_image', { document_id: DOC, page })
    expect(image.isError).toBeUndefined()
    expect(image.content[1]).toMatchObject({ type: 'image', mimeType: 'image/jpeg' })
  }
  const stored = JSON.parse(readFileSync(ledger, 'utf8'))
  expect([stored.requests.length, stored.images.length]).toEqual([2, 2])
  // Default minute limit is 2 images: refused without contacting the renderer.
  const before = gatewayCalls.length
  const refused = await tool('doc_page_image', { document_id: DOC, page: 3 })
  expect(refused.isError).toBe(true)
  expect(gatewayCalls.length).toBe(before)
  expect((await tool('doc_read_pages', { document_id: DOC, from: 1, to: 9 })).isError).toBe(true)
}, 30000)

test('an unreachable gateway returns isError without consuming the budget', async () => {
  await startChannel(await freePort())
  const result = await tool('doc_page_image', { document_id: DOC, page: 1 })
  expect(result.isError).toBe(true)
  expect((await tool('doc_list', {})).content[0].text).toBe('Document library unavailable')
  let ledgerExists = true
  try { readFileSync(join(home, '.visionclaude', 'request-ledger.json')) } catch { ledgerExists = false }
  expect(ledgerExists).toBe(false)
}, 30000)
