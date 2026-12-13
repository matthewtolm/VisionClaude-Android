// Loopback HTTP routes that expose stored part-search result sets to the media gateway (and Android).
// Local data only: no Claude request, no request budget, available while usage is suspended.
// Deletion requires an explicit confirm=true set by a confirmed Android action.
import { PartsStore, isUuid } from './parts'

const json = (data: unknown, status = 200) => Response.json(data, { status, headers: { 'Cache-Control': 'no-store' } })
const empty = (status: number) => new Response(null, { status, headers: { 'Cache-Control': 'no-store' } })

/** Handles /parts routes, or returns null so other routes can match. */
export async function handlePartsHttp(store: PartsStore, req: Request): Promise<Response | null> {
  const url = new URL(req.url)
  const path = url.pathname
  if (path !== '/parts' && !path.startsWith('/parts/')) return null
  try {
    if (path === '/parts') {
      if (req.method !== 'GET') return empty(405)
      return json({ sets: store.list() })
    }
    const id = path.slice('/parts/'.length)
    if (!isUuid(id)) return empty(404)
    if (req.method === 'GET') {
      const set = store.get(id)
      return set ? json({ set }) : empty(404)
    }
    if (req.method === 'DELETE') {
      if (url.searchParams.get('confirm') !== 'true') return empty(422)
      return store.delete(id) ? json({ deleted: true }) : empty(404)
    }
    return empty(405)
  } catch {
    // Inputs are validated above, so any store error means corrupt or insecure storage: fail closed.
    return empty(503)
  }
}
