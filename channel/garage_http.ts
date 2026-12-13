// Loopback HTTP routes that expose the garage to the media gateway (and from there to Android).
// They act on local profile data only: no Claude request, no request budget, available while
// usage is suspended. Deletion requires an explicit confirm=true set by a confirmed Android action.
import { GarageStore, isUuid } from './garage'
import { inspectIdentifier } from './vin'

const MAX_BODY = 1024
const json = (data: unknown, status = 200) => Response.json(data, { status, headers: { 'Cache-Control': 'no-store' } })
const empty = (status: number) => new Response(null, { status, headers: { 'Cache-Control': 'no-store' } })


/** Handles /garage routes, or returns null so other routes can match. */
export async function handleGarageHttp(store: GarageStore, req: Request): Promise<Response | null> {
  const url = new URL(req.url)
  const path = url.pathname
  if (path !== '/garage' && !path.startsWith('/garage/')) return null
  try {
    if (path === '/garage') {
      if (req.method !== 'GET') return empty(405)
      return json({ profiles: store.list(), active_id: store.activeId() })
    }
    if (path === '/garage/active' && req.method === 'POST') {
      const raw = await req.text()
      if (raw.length > MAX_BODY) return empty(413)
      let body: any
      try { body = JSON.parse(raw) } catch { return empty(400) }
      if (typeof body !== 'object' || body === null || Array.isArray(body) || Object.keys(body).join() !== 'id' ||
          (body.id !== null && !isUuid(body.id))) return empty(422)
      if (body.id !== null && !store.get(body.id)) return empty(404)
      store.setActive(body.id)
      return json({ active_id: body.id })
    }
    const id = path.slice('/garage/'.length)
    if (!isUuid(id)) return empty(404)
    if (req.method === 'GET') {
      const profile = store.get(id)
      if (!profile) return empty(404)
      const vin = profile.identity.vin ? inspectIdentifier(profile.identity.vin.value) : null
      return json({ profile, active: store.activeId() === id, vin_inspection: vin })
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
