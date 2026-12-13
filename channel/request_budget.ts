// Local admission counts, not provider tokens, quota or billing telemetry.
import { closeSync, fsyncSync, lstatSync, openSync, readFileSync, renameSync, unlinkSync, writeSync } from 'node:fs'

export type WindowName = 'minute' | 'hour' | 'day'
export const WINDOWS: ReadonlyArray<{ name: WindowName; seconds: number; suffix: string }> = [
  { name: 'minute', seconds: 60, suffix: 'MINUTE' },
  { name: 'hour', seconds: 3600, suffix: 'HOUR' },
  { name: 'day', seconds: 86400, suffix: 'DAY' },
]
export type WindowLimit = { requests: number; images: number }
export type BudgetLimits = Record<WindowName, WindowLimit>
// Conservative defaults and ceilings: the owner may lower these, never raise them.
export const DEFAULT_LIMITS: BudgetLimits = {
  minute: { requests: 6, images: 2 },
  hour: { requests: 40, images: 15 },
  day: { requests: 200, images: 60 },
}
const DAY_MS = 86_400_000
const MAX_ENTRIES = 1000

export function readLimits(env: Record<string, string | undefined>): BudgetLimits {
  function limit(key: string, fallback: number, min: number, max: number): number {
    const raw = env[key]
    if (raw === undefined) return fallback
    if (!/^(0|[1-9][0-9]*)$/.test(raw)) throw new Error('Invalid ' + key)
    const value = Number(raw)
    if (!Number.isSafeInteger(value) || value < min || value > max) throw new Error('Invalid ' + key)
    return value
  }
  const result = {} as BudgetLimits
  for (const { name, suffix } of WINDOWS) {
    const ceiling = DEFAULT_LIMITS[name]
    const requests = limit('VISIONCLAUDE_REQUESTS_PER_' + suffix, ceiling.requests, 1, ceiling.requests)
    const imageCeiling = Math.min(ceiling.images, requests)
    const images = limit('VISIONCLAUDE_IMAGES_PER_' + suffix, imageCeiling, 0, imageCeiling)
    result[name] = { requests, images }
  }
  return result
}

/** Wall-clock millisecond timestamps of admitted requests; images are also present in requests. */
export type LedgerState = { requests: number[]; images: number[] }
export interface LedgerStore {
  /** Returns null when no ledger exists yet; throws when the stored ledger cannot be trusted. */
  load(): LedgerState | null
  /** Throws when the ledger could not be durably written. */
  save(state: LedgerState): void
}

export function parseLedger(raw: string): LedgerState {
  const data = JSON.parse(raw)
  if (typeof data !== 'object' || data === null || data.version !== 1) throw new Error('Unsupported ledger')
  const list = (value: unknown): number[] => {
    if (!Array.isArray(value) || value.length > MAX_ENTRIES || !value.every(t => Number.isSafeInteger(t) && t >= 0))
      throw new Error('Invalid ledger entries')
    return value as number[]
  }
  const requests = list(data.requests)
  const images = list(data.images)
  if (images.length > requests.length) throw new Error('Inconsistent ledger')
  return { requests, images }
}

/** Private JSON file inside the operator's ~/.visionclaude directory, replaced atomically. */
export class FileLedgerStore implements LedgerStore {
  constructor(private path: string, private uid: number | undefined = process.getuid?.()) {}
  load(): LedgerState | null {
    let info
    try { info = lstatSync(this.path) } catch (error: any) {
      if (error?.code === 'ENOENT') return null
      throw error
    }
    if (!info.isFile() || (info.mode & 0o077) !== 0 || (this.uid !== undefined && info.uid !== this.uid) || info.size > 65536)
      throw new Error('Ledger file must be a private regular file')
    return parseLedger(readFileSync(this.path, 'utf8'))
  }
  save(state: LedgerState): void {
    const temporary = this.path + '.tmp'
    try { unlinkSync(temporary) } catch (error: any) { if (error?.code !== 'ENOENT') throw error }
    const fd = openSync(temporary, 'wx', 0o600)
    try {
      writeSync(fd, JSON.stringify({ version: 1, requests: state.requests, images: state.images }))
      fsyncSync(fd)
    } finally { closeSync(fd) }
    renameSync(temporary, this.path)
  }
}

export type Admission = 'admitted' | 'limited' | 'unavailable'
export type WindowSnapshot = { window: WindowName; seconds: number; requests: number; request_limit: number; images: number; image_limit: number }

export class RequestBudget {
  private state: LedgerState = { requests: [], images: [] }
  private limits: BudgetLimits
  /** True when a persisted ledger exists but cannot be trusted; admission then fails closed. */
  readonly invalid: boolean = false

  constructor(private now: () => number = () => Date.now(), limits: BudgetLimits = DEFAULT_LIMITS, private store?: LedgerStore) {
    // Re-validate supplied limits against the ceilings so callers cannot exceed defaults.
    const env: Record<string, string> = {}
    for (const { name, suffix } of WINDOWS) {
      env['VISIONCLAUDE_REQUESTS_PER_' + suffix] = String(limits[name].requests)
      env['VISIONCLAUDE_IMAGES_PER_' + suffix] = String(limits[name].images)
    }
    this.limits = readLimits(env)
    if (store) {
      try {
        const loaded = store.load()
        if (loaded) {
          // Entries far in the future indicate a large clock change; require operator review.
          const horizon = this.now() + DAY_MS
          if ([...loaded.requests, ...loaded.images].some(t => t > horizon)) throw new Error('Ledger from the future')
          this.state = loaded
        }
      } catch {
        this.invalid = true
      }
    }
  }

  private prune(now: number) {
    // Future entries stay counted: a backwards clock change makes limits stricter, never looser.
    this.state = {
      requests: this.state.requests.filter(t => now - t < DAY_MS),
      images: this.state.images.filter(t => now - t < DAY_MS),
    }
  }

  private count(list: number[], now: number, seconds: number) {
    return list.filter(t => now - t < seconds * 1000).length
  }

  admit(image: boolean): Admission {
    if (this.invalid) return 'unavailable'
    const now = this.now()
    this.prune(now)
    for (const { name, seconds } of WINDOWS) {
      const limit = this.limits[name]
      if (this.count(this.state.requests, now, seconds) >= limit.requests) return 'limited'
      if (image && this.count(this.state.images, now, seconds) >= limit.images) return 'limited'
    }
    const next = {
      requests: [...this.state.requests, now],
      images: image ? [...this.state.images, now] : this.state.images,
    }
    if (this.store) {
      // Record before admitting so a crash after notification can never lose the count.
      try { this.store.save(next) } catch { return 'unavailable' }
    }
    this.state = next
    return 'admitted'
  }

  snapshot(): { persistent: boolean; windows: WindowSnapshot[] } {
    const now = this.now()
    return {
      persistent: this.store !== undefined && !this.invalid,
      windows: WINDOWS.map(({ name, seconds }) => ({
        window: name, seconds,
        requests: this.count(this.state.requests, now, seconds), request_limit: this.limits[name].requests,
        images: this.count(this.state.images, now, seconds), image_limit: this.limits[name].images,
      })),
    }
  }
}
