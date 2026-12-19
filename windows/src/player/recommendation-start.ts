// Only one pending recommendation may replace the queue. Automatic continuation
// may start when no explicit request is pending, but never supersedes a click.
type Mode = 'mix' | 'tempo'
type Request = { mode: Mode; controller: AbortController }
let pending: Request | null = null

export function recommendationStartPending() { return pending !== null }

export function cancelRecommendationStart(mode: Mode) {
  if (pending?.mode !== mode) return
  const old = pending
  pending = null
  old.controller.abort()
}

export function startRecommendation<T>(
  mode: Mode, cancelled: T, run: (signal: AbortSignal) => Promise<T>,
  onCancel: () => void, automatic = false,
): Promise<T> {
  if (automatic && pending) return Promise.resolve(cancelled)
  const previous = pending
  const request = { mode, controller: new AbortController() }
  pending = request
  previous?.controller.abort()
  const signal = request.controller.signal
  let cancel!: () => void
  const cancellation = new Promise<T>(resolve => {
    cancel = () => { onCancel(); resolve(cancelled) }
    signal.addEventListener('abort', cancel, { once: true })
  })
  // Callers check the signal after awaits before mutating state; resolve the UI
  // immediately even if a provider is still finishing its current request.
  return Promise.race([run(signal), cancellation]).finally(() => {
    signal.removeEventListener('abort', cancel)
    if (pending === request) pending = null
  })
}
