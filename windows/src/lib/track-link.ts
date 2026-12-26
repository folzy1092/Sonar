import { isShareService, validId } from './share-link'

/** One active lookup. The next click supersedes it before a slow resolver can replace the queue. */
export function trackOpener<T extends { ref: string; available: boolean }>(
  find: (ref: string, isLatest: () => boolean) => Promise<T | undefined>, open: (track: T, isLatest: () => boolean) => void | Promise<void>, unavailable: () => void,
  scope: () => string | null, canOpen: (track: T) => boolean = () => true,
) {
  let request = 0
  let handoffs: Promise<void> = Promise.resolve()
  const handle = async (ref: string) => {
    const [service, id, ...extra] = ref.split(':')
    if (extra.length || !isShareService(service) || !validId(service, id)) return
    const seq = ++request, owner = scope()
    const latest = () => request === seq && owner === scope()
    const result = await find(ref, latest).catch(() => undefined)
    // Lookups overlap, decoder/rollback transactions do not. B never snapshots tentative A.
    const handoff = handoffs.then(async () => {
      if (!latest()) return
      if (!result?.available || result.ref !== ref || !canOpen(result)) return unavailable()
      try { await open(result, latest) } catch { if (latest()) unavailable() }
    })
    handoffs = handoff.catch(() => {})
    await handoff
  }
  return Object.assign(handle, { cancel: () => { request++ } })
}

/** A playlist click supersedes a pending track lookup, but does not touch playback or save anything. */
export function sharedLinkOpener(track: ReturnType<typeof trackOpener>, playlist: (code: string) => void) {
  return async (target: unknown) => {
    if (!target || typeof target !== 'object') return
    const item = target as { kind?: unknown; ref?: unknown; code?: unknown }
    if (item.kind === 'track' && typeof item.ref === 'string') await track(item.ref)
    else if (item.kind === 'playlist' && typeof item.code === 'string' && item.code.length === 7 && /^[A-Za-z0-9]{7}$/.test(item.code)) {
      track.cancel()
      playlist(item.code)
    }
  }
}

/** Queue inbox reads, but don't wait for the lookup/decoder of an older click. */
export function sharedLinkDrain(read: () => Promise<unknown>, open: (target: unknown) => Promise<void>, scope: () => string) {
  let reading = Promise.resolve()
  return () => {
    const owner = scope()
    reading = reading.then(async () => {
      if (owner !== scope()) return
      const target = await read()
      if (target && owner === scope()) void open(target).catch(() => {})
    }).catch(() => {})
    return reading
  }
}
