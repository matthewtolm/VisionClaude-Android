// End-to-end: real server.ts process, MCP handshake over stdio, loopback HTTP admission.
// No Claude account is involved; the test plays the MCP client role.
import { test, expect, beforeEach, afterEach } from 'bun:test'
import { mkdtempSync, rmSync, mkdirSync, writeFileSync, readFileSync, statSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import type { Subprocess } from 'bun'

const TOKEN = 't'.repeat(40)
let home = ''
let port = 0
let child: Subprocess<'pipe', 'pipe', 'inherit'> | null = null
let notifications: any[] = []

async function freePort(): Promise<number> {
  const server = Bun.serve({ hostname: '127.0.0.1', port: 0, fetch: () => new Response() })
  const value = server.port
  server.stop(true)
  return value
}

async function startChannel(extraEnv: Record<string, string> = {}) {
  notifications = []
  child = Bun.spawn(['bun', join(import.meta.dir, 'server.ts')], {
    env: { PATH: process.env.PATH ?? '', HOME: home, VISIONCLAUDE_CHANNEL_TOKEN: TOKEN, VISIONCLAUDE_CHANNEL_PORT: String(port), ...extraEnv },
    stdin: 'pipe', stdout: 'pipe', stderr: 'inherit',
  })
  // Collect JSON-RPC lines the channel writes to Claude Code.
  ;(async () => {
    const decoder = new TextDecoder()
    let buffer = ''
    for await (const chunk of child!.stdout) {
      buffer += decoder.decode(chunk)
      let newline
      while ((newline = buffer.indexOf('\n')) >= 0) {
        const line = buffer.slice(0, newline).trim()
        buffer = buffer.slice(newline + 1)
        if (line) notifications.push(JSON.parse(line))
      }
    }
  })()
  const send = (message: object) => { child!.stdin.write(JSON.stringify(message) + '\n'); child!.stdin.flush() }
  send({ jsonrpc: '2.0', id: 1, method: 'initialize', params: { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'integration-test', version: '1' } } })
  await waitFor(() => notifications.some(n => n.id === 1))
  send({ jsonrpc: '2.0', method: 'notifications/initialized' })
  await waitFor(async () => (await health())?.mcp_initialized === true)
  return send
}

async function waitFor(check: () => boolean | Promise<boolean>, timeout = 8000) {
  const end = Date.now() + timeout
  while (Date.now() < end) {
    try { if (await check()) return } catch {}
    await Bun.sleep(50)
  }
  throw new Error('Timed out')
}

async function call(path: string, init: RequestInit = {}) {
  return fetch(`http://127.0.0.1:${port}${path}`, { ...init, headers: { Authorization: 'Bearer ' + TOKEN, 'Content-Type': 'application/json', ...(init.headers ?? {}) } })
}
async function health() { return (await call('/health')).json() as Promise<any> }
async function message(text: string) { return call('/message', { method: 'POST', body: JSON.stringify({ text }) }) }

async function stopChannel() {
  if (child) { child.kill(); await child.exited; child = null }
}

beforeEach(async () => {
  home = mkdtempSync(join(tmpdir(), 'vc-channel-'))
  mkdirSync(join(home, '.visionclaude'), { mode: 0o700 })
  port = await freePort()
})
afterEach(async () => {
  await stopChannel()
  rmSync(home, { recursive: true, force: true })
})

test('rejects unauthenticated requests', async () => {
  await startChannel()
  const response = await fetch(`http://127.0.0.1:${port}/health`)
  expect(response.status).toBe(401)
}, 20000)

test('admits, notifies Claude, replies, and persists counts across restart', async () => {
  const send = await startChannel({ VISIONCLAUDE_REQUESTS_PER_MINUTE: '2' })
  const status = await health()
  expect(status).toMatchObject({ usage_suspended: false, usage_suspension_reason: null, usage_suspension_reset_at: null })
  expect(status.local_budget.persistent).toBe(true)
  expect(status.local_budget.windows.map((w: any) => w.window)).toEqual(['minute', 'hour', 'day'])

  const first = await message('hello')
  expect(first.status).toBe(202)
  const { id } = await first.json() as any
  await waitFor(() => notifications.some(n => n.method === 'notifications/claude/channel' && n.params?.meta?.message_id === id))
  // One unanswered request at a time.
  expect((await message('again')).status).toBe(429)
  send({ jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'reply', arguments: { message_id: id, text: 'hi there' } } })
  await waitFor(async () => ((await (await call('/reply/' + id)).json()) as any).status === 'completed')
  expect((await message('second')).status).toBe(202)

  const ledger = join(home, '.visionclaude', 'request-ledger.json')
  expect(statSync(ledger).mode & 0o777).toBe(0o600)
  expect(JSON.parse(readFileSync(ledger, 'utf8')).requests.length).toBe(2)

  // Restart: the per-minute limit of 2 must survive (previously counters reset on restart).
  await stopChannel()
  await startChannel({ VISIONCLAUDE_REQUESTS_PER_MINUTE: '2' })
  expect((await health()).local_budget.windows[0].requests).toBe(2)
  expect((await message('after restart')).status).toBe(429)
}, 30000)

test('provider exhaustion suspends admission and is reported', async () => {
  await startChannel()
  writeFileSync(join(home, '.visionclaude', 'usage.suspended'), '{"reason":"provider_exhausted","reset_at":"2026-12-13T05:00:00Z"}', { mode: 0o600 })
  const status = await health()
  expect(status).toMatchObject({ usage_suspended: true, usage_suspension_reason: 'provider_exhausted', usage_suspension_reset_at: '2026-12-13T05:00:00Z' })
  expect((await message('blocked')).status).toBe(503)
  // Nothing was counted for the rejected request.
  expect((await health()).local_budget.windows[0].requests).toBe(0)
}, 20000)

test('corrupt ledger fails closed as invalid_state', async () => {
  writeFileSync(join(home, '.visionclaude', 'request-ledger.json'), 'not json', { mode: 0o600 })
  await startChannel()
  const status = await health()
  expect(status).toMatchObject({ usage_suspended: true, usage_suspension_reason: 'invalid_state' })
  expect(status.local_budget.persistent).toBe(false)
  expect((await message('blocked')).status).toBe(503)
}, 20000)
