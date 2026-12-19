/** Native decisions carry no token. Only an unexpired lease of the current account may admit restricted builds. */
export type InstalledAccess =
  | { kind: 'disabled' | 'public' | 'unavailable' }
  | { kind: 'denied'; reason: 'sign_in_required' | 'access_denied' | 'unpublished' }
  | { kind: 'restricted'; validForMs: number; validUntilMs: number }

export type InstalledAccessView = InstalledAccess | { kind: 'checking' }

export const admitsInstalledBuild = (view: InstalledAccessView): boolean =>
  view.kind === 'disabled' || view.kind === 'public' || view.kind === 'restricted'

const MAX_LEASE_MS = 5 * 60_000
const RECHECK_MS = 30_000

type Lease = { answer: Extract<InstalledAccess, { kind: 'restricted' }>; monotonicEnd: number }

export class InstalledBuildGate {
  private scope = ''
  private generation = 0
  private pending = false
  private disposed = false
  private view: InstalledAccessView = { kind: 'checking' }
  private lease?: Lease
  private expiry?: ReturnType<typeof setTimeout>
  private recheck?: ReturnType<typeof setTimeout>

  constructor(
    private readonly request: () => Promise<InstalledAccess>,
    private readonly publish: (view: InstalledAccessView) => void,
    private readonly monotonic = () => performance.now(),
    private readonly wall = () => Date.now(),
  ) {}

  refresh(scope: string) {
    if (this.disposed || this.view.kind === 'public' || this.view.kind === 'disabled') return
    if (this.scope !== scope) {
      this.scope = scope
      this.generation++
      this.pending = false
      this.clearLease()
      this.show({ kind: 'checking' })
    }
    this.expire()
    if (this.pending) return
    this.pending = true
    const generation = this.generation
    const finish = (answer: InstalledAccess) => {
      if (this.disposed || generation !== this.generation) return
      this.pending = false
      this.expire()
      if (answer.kind === 'restricted') {
        const duration = Math.min(answer.validForMs, answer.validUntilMs - this.wall(), MAX_LEASE_MS)
        if (!(duration > 0) || !Number.isFinite(duration)) {
          this.clearLease()
          this.show({ kind: 'unavailable' })
          return
        }
        this.clearLease()
        this.lease = { answer, monotonicEnd: this.monotonic() + duration }
        this.armExpiry(duration)
        this.show(answer)
      } else if (answer.kind !== 'unavailable' || !this.lease) {
        this.clearLease()
        this.show(answer)
      }
      if (this.recheck) clearTimeout(this.recheck)
      if (this.view.kind !== 'public' && this.view.kind !== 'disabled') {
        this.recheck = setTimeout(() => this.refresh(this.scope), RECHECK_MS)
      }
    }
    void this.request().then(finish, () => finish({ kind: 'unavailable' }))
  }

  private show(next: InstalledAccessView) {
    this.view = next
    this.publish(next)
  }

  private armExpiry(delay: number) {
    if (this.expiry) clearTimeout(this.expiry)
    this.expiry = setTimeout(() => {
      if (this.expire()) this.refresh(this.scope)
    }, delay)
  }

  private expire(): boolean {
    const lease = this.lease
    if (!lease) return false
    const remaining = Math.min(lease.monotonicEnd - this.monotonic(), lease.answer.validUntilMs - this.wall())
    if (remaining > 0) {
      this.armExpiry(remaining)
      return false
    }
    this.clearLease()
    this.show({ kind: 'denied', reason: 'access_denied' })
    return true
  }

  private clearLease() {
    if (this.expiry) clearTimeout(this.expiry)
    this.expiry = undefined
    this.lease = undefined
  }

  dispose() {
    this.disposed = true
    this.clearLease()
    if (this.recheck) clearTimeout(this.recheck)
  }
}
