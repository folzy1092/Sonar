// У скрытого WKWebView таймер страницы может срабатывать раз в секунду.
// Пустой источник даёт событие ended по времени работающего аудиографа.
// Обычный таймер сохраняется на случай приостановки или смены устройства.
export function scheduleBlendTick(run: () => void, delay: number, ctx?: AudioContext | null): () => void {
  let pending = true
  let source: ConstantSourceNode | undefined
  function cancel() {
    pending = false
    clearTimeout(timer)
    if (source) {
      source.onended = null
      source.disconnect()
      source = undefined
    }
  }
  function fire() {
    if (!pending) return
    cancel()
    run()
  }

  const timer = setTimeout(fire, delay)
  if (ctx?.state === 'running') {
    try {
      source = ctx.createConstantSource()
      source.offset.value = 0
      source.onended = fire
      source.connect(ctx.destination)
      source.start()
      source.stop(ctx.currentTime + delay / 1000)
    } catch {
      if (source) {
        source.onended = null
        source.disconnect()
      }
    }
  }
  return cancel
}
