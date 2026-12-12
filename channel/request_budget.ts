// Local request counts, not provider tokens or billing telemetry.
export class RequestBudget {
  private requests: number[] = []
  private images: number[] = []
  constructor(private now: () => number = () => performance.now()) {}
  admit(image: boolean): boolean {
    const now = this.now()
    this.requests = this.requests.filter(t => now - t < 60000)
    this.images = this.images.filter(t => now - t < 60000)
    if (this.requests.length >= 6 || (image && this.images.length >= 2)) return false
    this.requests.push(now)
    if (image) this.images.push(now)
    return true
  }
}
