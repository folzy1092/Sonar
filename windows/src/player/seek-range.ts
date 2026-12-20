// Нативный range сам двигает ручку мышью, касанием и клавиатурой. Здесь только срок жизни
// предпросмотра: отменённый жест или жест от прежнего источника не отправляет перемотку.
type Source = string | number | null
interface Options {
  source: Source
  liveSource: () => Source
  position: () => number
  preview: (ms: number | null) => void
  seek: (ms: number) => void
}

export function seekRange(input: HTMLInputElement, options: Options) {
  let gesture: { source: Source; pointer: number | null; previewing: boolean } | null = null
  let timer: ReturnType<typeof setTimeout> | undefined

  const clearPreview = () => {
    if (!gesture?.previewing) return
    gesture.previewing = false
    options.preview(null)
  }
  const reset = (restore: boolean) => {
    clearTimeout(timer)
    clearPreview()
    gesture = null
    if (restore) input.value = String(options.position())
  }
  const invalidate = () => {
    if (!gesture) return
    gesture.source = null // change от этого нажатия пропускаем, даже если он придёт после смены источника
    clearPreview()
    input.value = String(options.position())
  }
  const valid = () => gesture?.source != null && gesture.source === options.liveSource() && !input.disabled

  const down = (e: PointerEvent) => {
    if (!e.isPrimary || e.button !== 0) return
    reset(false)
    gesture = { source: options.liveSource(), pointer: e.pointerId, previewing: false }
  }
  const released = (e: PointerEvent) => {
    const ended = gesture
    if (!ended || ended.pointer !== e.pointerId) return
    // Нативный change может прийти уже после pointerup. Если его нет (значение не изменилось),
    // вернуть текущее время после событий отпускания, не вмешиваясь в следующее нажатие.
    clearTimeout(timer)
    timer = setTimeout(() => { if (gesture === ended) reset(true) }, 0)
  }
  const cancelled = (e: PointerEvent) => {
    if (gesture?.pointer !== e.pointerId) return
    invalidate()
    released(e)
  }
  const keydown = () => {
    if (gesture?.source === null) reset(true)
  }
  const preview = () => {
    if (!gesture) gesture = { source: options.liveSource(), pointer: null, previewing: false }
    if (!gesture || !valid()) { invalidate(); return }
    gesture.previewing = true
    options.preview(input.valueAsNumber)
  }
  const change = () => {
    const ms = input.valueAsNumber
    const commit = valid() && gesture?.previewing && Number.isFinite(ms)
    reset(!commit)
    if (commit) options.seek(ms)
  }

  input.addEventListener('pointerdown', down)
  input.addEventListener('lostpointercapture', released)
  input.addEventListener('keydown', keydown)
  input.addEventListener('input', preview)
  input.addEventListener('change', change)
  const owner = input.ownerDocument.defaultView
  owner?.addEventListener('pointerup', released, true)
  owner?.addEventListener('pointercancel', cancelled, true)
  owner?.addEventListener('blur', invalidate)
  return {
    update(next: Options) {
      const changed = next.source !== options.source
      options = next
      if (changed) invalidate()
    },
    destroy() {
      reset(false)
      owner?.removeEventListener('pointerup', released, true)
      owner?.removeEventListener('pointercancel', cancelled, true)
      owner?.removeEventListener('blur', invalidate)
      input.removeEventListener('pointerdown', down)
      input.removeEventListener('lostpointercapture', released)
      input.removeEventListener('keydown', keydown)
      input.removeEventListener('input', preview)
      input.removeEventListener('change', change)
    },
  }
}
