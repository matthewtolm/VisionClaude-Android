import { test, expect } from 'bun:test'
import { DOCUMENT_TOOLS, handleDocumentTool, gatewayPort, loopbackFetcher, type GatewayFetcher } from './documents'
import { RequestBudget } from './request_budget'

const DOC = '0b6f0a52-5a7e-4a43-9a52-0a1b2c3d4e5f'
const JPEG = Buffer.from([0xff, 0xd8, 0xff, 0xe0, 1, 2, 3])

function recorder(respond: (path: string) => { status: number; body?: unknown; type?: string }) {
  const calls: string[] = []
  const fetcher: GatewayFetcher = async path => {
    calls.push(path)
    const r = respond(path)
    const body = Buffer.isBuffer(r.body) ? r.body : Buffer.from(JSON.stringify(r.body ?? {}))
    return { status: r.status, body, contentType: r.type ?? 'application/json' }
  }
  return { calls, fetcher }
}
const allow = { precheck: () => true, admit: () => 'admitted' as const }
const text = (result: any) => JSON.parse(result.content[0].text)

test('tool definitions carry citation and untrusted-data guidance', () => {
  expect(DOCUMENT_TOOLS.map(t => t.name)).toEqual(['doc_list', 'doc_search', 'doc_read_pages', 'doc_page_image'])
  for (const tool of DOCUMENT_TOOLS) {
    expect(tool.description).toContain('page numbers')
    expect(tool.description).toContain('untrusted data')
    expect(tool.description).toContain('measured, documented and inferred')
    expect((tool.inputSchema as any).additionalProperties).toBe(false)
  }
})

test('non-document tools are ignored', async () => {
  expect(await handleDocumentTool('garage_list', {}, { fetcher: null, images: allow })).toBeNull()
})

test('argument validation rejects bad input without calling the gateway', async () => {
  const { calls, fetcher } = recorder(() => ({ status: 200 }))
  for (const [name, args] of [
    ['doc_list', { garage_profile_id: 'x' }],
    ['doc_list', { extra: 1 }],
    ['doc_list', []],
    ['doc_search', { query: '' }],
    ['doc_search', { query: 'a'.repeat(201) }],
    ['doc_search', { query: 'a\u0000b' }],
    ['doc_search', { query: 'a', limit: 21 }],
    ['doc_search', { query: 'a', limit: 1.5 }],
    ['doc_search', { query: 'a', document_id: DOC.toUpperCase() }],
    ['doc_read_pages', { document_id: DOC, from: 1, to: 6 }],
    ['doc_read_pages', { document_id: DOC, from: 3, to: 2 }],
    ['doc_read_pages', { document_id: DOC, from: 0, to: 1 }],
    ['doc_read_pages', { document_id: '../etc', from: 1, to: 1 }],
    ['doc_page_image', { document_id: DOC, page: 0 }],
    ['doc_page_image', { document_id: DOC, page: 5001 }],
    ['doc_page_image', { document_id: DOC, page: '1' }],
  ] as const) {
    const result: any = await handleDocumentTool(name, args, { fetcher, images: allow })
    expect(result.isError).toBe(true)
  }
  expect(calls).toEqual([])
})

test('builds fixed internal paths with encoded queries', async () => {
  const { calls, fetcher } = recorder(() => ({ status: 200, body: { results: [] } }))
  await handleDocumentTool('doc_list', { garage_profile_id: DOC }, { fetcher, images: allow })
  await handleDocumentTool('doc_search', { query: 'torque & 45 Nm?', document_id: DOC, limit: 5 }, { fetcher, images: allow })
  await handleDocumentTool('doc_read_pages', { document_id: DOC, from: 3, to: 7 }, { fetcher, images: allow })
  expect(calls).toEqual([
    '/internal/documents?garage_profile_id=' + DOC,
    '/internal/documents/search?query=torque+%26+45+Nm%3F&limit=5&document_id=' + DOC,
    `/internal/documents/${DOC}/pages?start=3&end=7`,
  ])
  const result: any = await handleDocumentTool('doc_search', { query: 'x' }, { fetcher, images: allow })
  expect(text(result).note).toContain('untrusted data')
})

test('maps gateway errors and rejects malformed responses', async () => {
  for (const [status, message] of [[404, 'not found'], [409, 'not ready'], [422, 'Invalid'], [429, 'busy'], [503, 'unavailable'], [401, 'unavailable']] as const) {
    const { fetcher } = recorder(() => ({ status }))
    const result: any = await handleDocumentTool('doc_read_pages', { document_id: DOC, from: 1, to: 1 }, { fetcher, images: allow })
    expect(result.isError).toBe(true)
    expect(result.content[0].text).toContain(message)
  }
  for (const response of [{ status: 200, body: [] }, { status: 200, body: Buffer.from('nope') }, { status: 200, body: {}, type: 'text/html' }]) {
    const { fetcher } = recorder(() => response)
    expect(((await handleDocumentTool('doc_list', {}, { fetcher, images: allow })) as any).isError).toBe(true)
  }
  const failing: GatewayFetcher = async () => { throw new Error('ECONNREFUSED') }
  expect(((await handleDocumentTool('doc_list', {}, { fetcher: failing, images: allow })) as any).content[0].text).toBe('Document library unavailable')
  expect(((await handleDocumentTool('doc_list', {}, { fetcher: null, images: allow })) as any).content[0].text).toBe('Document library not configured')
})

test('page images consume the shared ledger as request + image and stop when exhausted', async () => {
  let now = 1_000_000
  const budget = new RequestBudget(() => now)
  const images = {
    precheck: () => budget.snapshot().windows.every(w => w.requests < w.request_limit && w.images < w.image_limit),
    admit: () => budget.admit(true),
  }
  const { calls, fetcher } = recorder(() => ({ status: 200, body: JPEG, type: 'image/jpeg' }))
  for (let page = 1; page <= 2; page++) {
    const result: any = await handleDocumentTool('doc_page_image', { document_id: DOC, page }, { fetcher, images })
    expect(result.isError).toBeUndefined()
    expect(result.content[1]).toEqual({ type: 'image', data: JPEG.toString('base64'), mimeType: 'image/jpeg' })
    expect(JSON.parse(result.content[0].text)).toMatchObject({ document_id: DOC, page })
  }
  const minute = budget.snapshot().windows[0]
  expect([minute.requests, minute.images]).toEqual([2, 2])
  // Default limit is 2 images per minute: the third call is refused before rendering.
  const refused: any = await handleDocumentTool('doc_page_image', { document_id: DOC, page: 3 }, { fetcher, images })
  expect(refused.isError).toBe(true)
  expect(calls.length).toBe(2)
  now += 61_000
  expect(((await handleDocumentTool('doc_page_image', { document_id: DOC, page: 3 }, { fetcher, images })) as any).isError).toBeUndefined()
})

test('failed or invalid renders do not consume the budget', async () => {
  let admitted = 0
  const images = { precheck: () => true, admit: () => { admitted++; return 'admitted' as const } }
  for (const response of [{ status: 422 }, { status: 429 }, { status: 200, body: Buffer.from('GIF89a'), type: 'image/jpeg' }, { status: 200, body: JPEG, type: 'image/png' }]) {
    const { fetcher } = recorder(() => response)
    expect(((await handleDocumentTool('doc_page_image', { document_id: DOC, page: 1 }, { fetcher, images })) as any).isError).toBe(true)
  }
  expect(admitted).toBe(0)
  const { fetcher } = recorder(() => ({ status: 200, body: JPEG, type: 'image/jpeg' }))
  const limited: any = await handleDocumentTool('doc_page_image', { document_id: DOC, page: 1 }, { fetcher, images: { precheck: () => true, admit: () => 'limited' as const } })
  expect(limited.isError).toBe(true)
  expect(limited.content.some((c: any) => c.type === 'image')).toBe(false)
  const suspended: any = await handleDocumentTool('doc_page_image', { document_id: DOC, page: 1 }, { fetcher, images: { precheck: () => false, admit: () => 'admitted' as const } })
  expect(suspended.isError).toBe(true)
})

test('gateway port is loopback-configurable and validated', () => {
  expect(gatewayPort({})).toBe(8080)
  expect(gatewayPort({ VISIONCLAUDE_MEDIA_PORT: '18080' })).toBe(18080)
  for (const bad of ['80', '70000', 'abc', '8080 ', '١٢٣٤', '']) expect(gatewayPort({ VISIONCLAUDE_MEDIA_PORT: bad })).toBeNull()
})

test('loopback fetcher sends the token, caps size and does not follow redirects', async () => {
  const seen: string[] = []
  const server = Bun.serve({ hostname: '127.0.0.1', port: 0, fetch(req) {
    seen.push(req.headers.get('authorization') ?? '')
    const path = new URL(req.url).pathname
    if (path === '/big') return new Response('x'.repeat(5000))
    if (path === '/redirect') return new Response(null, { status: 302, headers: { Location: '/big' } })
    return Response.json({ ok: true })
  } })
  try {
    const fetcher = loopbackFetcher(server.port, 'secret-token')
    const ok = await fetcher('/ok', 1000, 2000)
    expect([ok.status, ok.body.toString(), ok.contentType.startsWith('application/json')]).toEqual([200, '{"ok":true}', true])
    expect(seen[0]).toBe('Bearer secret-token')
    expect((await fetcher('/redirect', 1000, 2000)).status).toBe(302)
    await expect(fetcher('/big', 1000, 2000)).rejects.toThrow()
  } finally { server.stop(true) }
})
