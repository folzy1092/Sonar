// Ссылка могла истечь или быть отозвана, пока карточка была в фоне.
// После возврата скрываем старое содержимое до ответа. Сервер без HEAD
// не должен превращать каждое переключение окна в новый просмотр.
export function watchListAccess(
  check: () => Promise<void>,
  offline: () => boolean,
  clear: (reason: 'missing' | 'error' | 'offline') => void,
  conceal: (value: boolean) => void,
) {
  let generation = 0, busy = false, stopped = false, hidden = false
  function stop() {
    stopped = true
    clearInterval(timer)
    document.removeEventListener('visibilitychange', visibility)
    window.removeEventListener('pagehide', hide)
    window.removeEventListener('pageshow', restore)
  }
  function hide() {
    generation++
    busy = false
    hidden = true
    conceal(true)
  }
  function restore(event: PageTransitionEvent) {
    if (event.persisted) visibility()
  }
  function visibility() {
    if (document.hidden) hide()
    else if (hidden) void refresh(true)
  }
  async function refresh(returned: boolean) {
    if (stopped || busy || document.hidden) return
    if (offline()) return clear('offline')
    const ticket = ++generation
    busy = true
    try {
      await check()
      if (!stopped && ticket === generation) { hidden = false; conceal(false) }
    } catch (error) {
      if (stopped || ticket !== generation) return
      if (String(error) === 'unsupported') {
        conceal(false)
        stop()
      } else if (String(error) === 'not_found') clear('missing')
      else if (returned || hidden) clear('error')
    } finally {
      if (ticket === generation) busy = false
    }
  }
  const timer = setInterval(() => void refresh(false), 60_000)
  document.addEventListener('visibilitychange', visibility)
  window.addEventListener('pagehide', hide)
  window.addEventListener('pageshow', restore)
  if (document.hidden) hide()
  return stop
}
