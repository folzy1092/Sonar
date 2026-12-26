// Клавиатуру и обычный ползунок ведёт браузер. При точной перемотке движение вдали
// от дорожки замедляет ход ручки. До отпускания меняется только предпросмотр.
type Source = string | number | null
interface Options {
  source: Source
  liveSource: () => Source
  position: () => number
  preview: (ms: number | null) => void
  seek: (ms: number) => void
  precision?: (divisor: number) => void
}

export function scrubDivisor(offset: number): 1 | 4 | 10 {
  const distance = Math.abs(offset)
  return distance >= 76 ? 10 : distance >= 32 ? 4 : 1
}

interface Drag {
  x: number
  y: number
  position: number
  max: number
  width: number
  left: number
  step: string
}

export function seekRange(input: HTMLInputElement, options: Options) {
  let gesture: { source: Source; pointer: number | null; previewing: boolean } | null = null
  let drag: Drag | undefined
  let timer: ReturnType<typeof setTimeout> | undefined

  const clearPreview = () => {
    if (!gesture?.previewing) return
    gesture.previewing = false
    options.preview(null)
  }
  const endDrag = () => {
    if (!drag) return
    const old = drag
    drag = undefined
    input.step = old.step
    options.precision?.(1)
    const id = gesture?.pointer
    if (id != null && input.hasPointerCapture(id)) input.releasePointerCapture(id)
  }
  const reset = (restore: boolean) => {
    endDrag()
    clearTimeout(timer)
    clearPreview()
    gesture = null
    if (restore) input.value = String(options.position())
  }
  const invalidate = () => {
    if (!gesture) return
    endDrag()
    gesture.source = null // change от этого нажатия пропускаем, даже если он придёт после смены источника
    clearPreview()
    input.value = String(options.position())
  }
  const valid = () => gesture?.source != null && gesture.source === options.liveSource() && !input.disabled

  const down = (e: PointerEvent) => {
    if (!e.isPrimary || e.button !== 0) return
    reset(false)
    gesture = { source: options.liveSource(), pointer: e.pointerId, previewing: false }
    if (!options.precision || !valid()) return
    const box = input.getBoundingClientRect()
    const max = Number(input.max)
    if (!box.width || max <= 1 || !Number.isFinite(max)) return
    try { input.setPointerCapture(e.pointerId) } catch { return }
    e.preventDefault()
    input.focus({ preventScroll: true })
    const fraction = Math.max(0, Math.min(1, (e.clientX - box.left) / box.width))
    const current = Math.max(0, Math.min(max, options.position()))
    // При захвате ручки сохраняем точное место, а не округлённую координату пикселя.
    const start = Math.abs(current / max - fraction) * box.width <= 6 ? current : fraction * max
    drag = { x: e.clientX, y: e.clientY, position: start, max, width: box.width, left: box.left, step: input.step }
    input.step = '1'
    updateDrag(e)
  }
  const updateDrag = (e: PointerEvent) => {
    if (!drag || gesture?.pointer !== e.pointerId) return
    if (!valid() || Number(input.max) !== drag.max) { invalidate(); return }
    const divisor = scrubDivisor(e.clientY - drag.y)
    // Интегрируем сдвиг. При смене масштаба и возвращении к полосе время не прыгает.
    const delta = (e.clientX - drag.x) * drag.max / drag.width / divisor
    drag.x = divisor === 1 ? Math.max(drag.left, Math.min(drag.left + drag.width, e.clientX)) : e.clientX
    drag.position = Math.max(0, Math.min(drag.max, drag.position + delta))
    if (divisor === 1) {
      if (e.clientX <= drag.left) drag.position = 0
      if (e.clientX >= drag.left + drag.width) drag.position = drag.max
    }
    const ms = Math.round(drag.position)
    input.value = String(ms)
    gesture.previewing = true
    options.precision?.(divisor)
    options.preview(ms)
  }
  const lost = (e: PointerEvent) => {
    if (drag && gesture?.pointer === e.pointerId) { invalidate(); return }
    released(e)
  }
  const released = (e: PointerEvent) => {
    const ended = gesture
    if (!ended || ended.pointer !== e.pointerId) return
    if (drag) {
      updateDrag(e)
      if (drag && valid()) {
        const ms = Math.round(drag.position)
        reset(false)
        options.seek(ms)
        return
      }
    }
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
  const keydown = (e: KeyboardEvent) => {
    if (drag && e.key === 'Escape') {
      e.preventDefault()
      e.stopPropagation()
      invalidate()
      return
    }
    if (drag) { invalidate(); return }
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
  input.addEventListener('lostpointercapture', lost)
  input.addEventListener('keydown', keydown)
  input.addEventListener('input', preview)
  input.addEventListener('change', change)
  const owner = input.ownerDocument.defaultView
  owner?.addEventListener('pointermove', updateDrag, true)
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
      owner?.removeEventListener('pointermove', updateDrag, true)
      owner?.removeEventListener('pointerup', released, true)
      owner?.removeEventListener('pointercancel', cancelled, true)
      owner?.removeEventListener('blur', invalidate)
      input.removeEventListener('pointerdown', down)
      input.removeEventListener('lostpointercapture', lost)
      input.removeEventListener('keydown', keydown)
      input.removeEventListener('input', preview)
      input.removeEventListener('change', change)
    },
  }
}
