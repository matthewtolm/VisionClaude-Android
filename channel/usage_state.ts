// Operator-controlled usage suspension state. Fails closed: anything unexpected suspends admission.
import { lstatSync, readFileSync } from 'node:fs'
import { join } from 'node:path'

export type SuspensionReason = 'operator' | 'provider_exhausted' | 'invalid_state'
export type UsageState = { suspended: boolean; reason: SuspensionReason | null; reset_at: string | null }

const NOT_SUSPENDED: UsageState = { suspended: false, reason: null, reset_at: null }
const INVALID: UsageState = { suspended: true, reason: 'invalid_state', reset_at: null }
const ISO_UTC = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d{1,6})?)?Z$/

/** Parses marker contents. An empty marker (legacy `usage_lock.py suspend`) means an operator suspension. */
export function parseMarker(contents: string): UsageState {
  if (contents.trim() === '') return { suspended: true, reason: 'operator', reset_at: null }
  try {
    const data = JSON.parse(contents)
    if (typeof data !== 'object' || data === null) return INVALID
    if (data.reason === 'operator' && data.reset_at === undefined) return { suspended: true, reason: 'operator', reset_at: null }
    if (data.reason === 'provider_exhausted') {
      if (data.reset_at === undefined || data.reset_at === null) return { suspended: true, reason: 'provider_exhausted', reset_at: null }
      if (typeof data.reset_at === 'string' && data.reset_at.length <= 64 && ISO_UTC.test(data.reset_at) && !Number.isNaN(Date.parse(data.reset_at)))
        return { suspended: true, reason: 'provider_exhausted', reset_at: data.reset_at }
    }
    return INVALID
  } catch {
    return INVALID
  }
}

/** Reads `<root>/usage.suspended`; the root must be a private directory owned by this user. */
export function readUsageState(root: string, uid: number | undefined = process.getuid?.()): UsageState {
  try {
    const info = lstatSync(root)
    if (!info.isDirectory() || (info.mode & 0o077) !== 0 || (uid !== undefined && info.uid !== uid)) return INVALID
    const marker = join(root, 'usage.suspended')
    let stat
    try { stat = lstatSync(marker) } catch (error: any) {
      return error?.code === 'ENOENT' ? NOT_SUSPENDED : INVALID
    }
    if (!stat.isFile() || stat.size > 4096) return INVALID
    return parseMarker(readFileSync(marker, 'utf8'))
  } catch {
    return INVALID
  }
}
