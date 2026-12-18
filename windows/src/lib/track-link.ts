import { isShareService, validId } from './share-link'

/** One active lookup. The next click supersedes it before a slow resolver can replace the queue. */
export function trackOpener<T extends { ref: string; available: boolean }>(
  find: (ref: string) => Promise<T | undefined>, open: (track: T, isLatest: () => boolean) => void, unavailable: () => void,
  scope: () => string | null, canOpen: (track: T) => boolean = () => true,
) {
  let request = 0
  return async (ref: string) => {
    const [service, id, ...extra] = ref.split(':')
    if (extra.length || !isShareService(service) || !validId(service, id)) return
    const seq = ++request, owner = scope()
    const result = await find(ref).catch(() => undefined)
    if (request !== seq || owner !== scope()) return
    if (!result?.available || result.ref !== ref || !canOpen(result)) return unavailable()
    open(result, () => request === seq)
  }
}
