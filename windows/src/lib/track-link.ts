import { isShareService, validId } from './share-link'

/** One active lookup. The next click supersedes it before a slow resolver can replace the queue. */
export function trackOpener<T extends { ref: string; available: boolean }>(
  find: (ref: string) => Promise<T | undefined>, open: (track: T, isLatest: () => boolean) => void | Promise<void>, unavailable: () => void,
  scope: () => string | null, canOpen: (track: T) => boolean = () => true,
) {
  let request = 0
  let handoffs: Promise<void> = Promise.resolve()
  return async (ref: string) => {
    const [service, id, ...extra] = ref.split(':')
    if (extra.length || !isShareService(service) || !validId(service, id)) return
    const seq = ++request, owner = scope()
    const result = await find(ref).catch(() => undefined)
    const latest = () => request === seq && owner === scope()
    // Lookups overlap, decoder/rollback transactions do not. B never snapshots tentative A.
    const handoff = handoffs.then(async () => {
      if (!latest()) return
      if (!result?.available || result.ref !== ref || !canOpen(result)) return unavailable()
      try { await open(result, latest) } catch { if (latest()) unavailable() }
    })
    handoffs = handoff.catch(() => {})
    await handoff
  }
}
