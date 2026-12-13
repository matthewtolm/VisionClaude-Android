// Local request counts, not provider tokens or billing telemetry.
export type BudgetLimits = { requests: number; images: number }
export function readLimits(env: Record<string, string | undefined>): BudgetLimits {
  function limit(key: string, fallback: number, min: number, max: number): number {
    const raw = env[key]
    if (raw === undefined) return fallback
    if (!/^(0|[1-9][0-9]*)$/.test(raw)) throw new Error('Invalid ' + key)
    const value = Number(raw)
    if (!Number.isSafeInteger(value) || value < min || value > max) throw new Error('Invalid ' + key)
    return value
  }
  const requests = limit('VISIONCLAUDE_REQUESTS_PER_MINUTE', 6, 1, 6)
  const images = limit('VISIONCLAUDE_IMAGES_PER_MINUTE', Math.min(2, requests), 0, Math.min(2, requests))
  return { requests, images }
}
export class RequestBudget {
  private requests: number[] = []
  private images: number[] = []
  private limits: BudgetLimits
  constructor(private now: () => number = () => performance.now(), limits: BudgetLimits = { requests: 6, images: 2 }) {
    this.limits = readLimits({ VISIONCLAUDE_REQUESTS_PER_MINUTE: String(limits.requests), VISIONCLAUDE_IMAGES_PER_MINUTE: String(limits.images) })
  }
  admit(image: boolean): boolean {
    const now = this.now()
    this.requests = this.requests.filter(t => now - t < 60000)
    this.images = this.images.filter(t => now - t < 60000)
    if (this.requests.length >= this.limits.requests || (image && this.images.length >= this.limits.images)) return false
    this.requests.push(now)
    if (image) this.images.push(now)
    return true
  }
}
