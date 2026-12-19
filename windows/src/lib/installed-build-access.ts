/** Native decisions carry no token. Only an unexpired lease of the current account may admit restricted builds. */
export type InstalledAccess =
  | { kind: 'disabled' | 'public' | 'offline' | 'unavailable' }
  | { kind: 'denied'; reason: 'sign_in_required' | 'access_denied' | 'unpublished' }
  | { kind: 'restricted'; validForMs: number; validUntilMs: number; offlineUntilMs?: number }

export type InstalledAccessView = InstalledAccess | { kind: 'checking' }

export const admitsInstalledBuild = (view: InstalledAccessView): boolean =>
  view.kind === 'disabled' || view.kind === 'public' || view.kind === 'restricted'

const MAX_LEASE_MS = 5 * 60_000
const MAX_OFFLINE_MS = 60 * 60_000
const RECHECK_MS = 30_000

type Lease = {
  answer: Extract<InstalledAccess, { kind: 'restricted' }>
  onlineEnd: number
  offlineEnd: number
  offlineUntil: number
  offline: boolean
}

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
        const wall = this.wall()
        const mono = this.monotonic()
        const duration = Math.min(answer.validForMs, answer.validUntilMs - wall, MAX_LEASE_MS)
        const offlineUntil = answer.offlineUntilMs ?? answer.validUntilMs
        const offlineDuration = Math.min(offlineUntil - wall, MAX_OFFLINE_MS)
        this.clearLease()
        if (duration > 0 && offlineDuration >= duration && Number.isFinite(duration) && Number.isFinite(offlineDuration)) {
          this.lease = { answer, onlineEnd: mono + duration, offlineEnd: mono + offlineDuration, offlineUntil, offline: false }
          this.armExpiry(duration)
          this.show(answer)
        } else {
          this.show({ kind: 'unavailable' })
        }
      } else if (answer.kind === 'offline') {
        const lease = this.lease
        if (lease && this.remaining(lease, true) > 0) {
          lease.offline = true
          this.armExpiry(this.remaining(lease, true))
          if (this.view.kind !== 'restricted') this.show(lease.answer)
        } else {
          this.clearLease()
          this.show({ kind: 'unavailable' })
        }
      } else {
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

  private remaining(lease: Lease, offline: boolean) {
    return Math.min(
      (offline ? lease.offlineEnd : lease.onlineEnd) - this.monotonic(),
      (offline ? lease.offlineUntil : lease.answer.validUntilMs) - this.wall(),
    )
  }

  private expire(): boolean {
    const lease = this.lease
    if (!lease) return false
    const remaining = this.remaining(lease, lease.offline)
    if (remaining > 0) {
      this.armExpiry(remaining)
      return false
    }
    const grace = this.remaining(lease, true)
    if (grace > 0 && !lease.offline) {
      // Не пускаем по истекшей проверке, пока запрос не подтвердит отсутствие связи.
      this.armExpiry(grace)
    } else {
      this.clearLease()
    }
    if (this.view.kind !== 'restricted') return false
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
