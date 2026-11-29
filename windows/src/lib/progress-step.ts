// Шаг полосы прогресса. Позиция трека приходит каждый кадр (`player.onFrame`), но полоса за кадр сдвигается на сотые
// доли пикселя: писать её в DOM 60 раз в секунду — значит 60 раз в секунду пересчитывать стили всего, что наследует
// переменную (у мини-плеера — ~165 элементов; это давало мегабайты мусора в секунду и грузило процессор).
// Пишем, только когда полоса сдвинулась на полпикселя экрана: у трека на 4 минуты — несколько раз в секунду.

/** Меньше шагов не бывает: узкая полоса (кольцо на обложке) всё равно идёт плавно. */
export const MIN_STEPS = 200

/**
 * `width()` — ширина полосы в CSS-пикселях (0 — ещё не измерена), `dpr()` — плотность экрана.
 * Возвращает функцию: доля 0…1 → округлённая доля, если полоса сдвинулась, иначе `null` (в DOM не писать).
 */
export function progressStepper(width: () => number, dpr: () => number = () => globalThis.devicePixelRatio || 1) {
  let last = Number.NaN
  let lastSteps = 0
  return (p: number): number | null => {
    const steps = Math.max(MIN_STEPS, Math.round(width() * dpr() * 2))
    const clamped = Number.isFinite(p) ? Math.min(1, Math.max(0, p)) : 0
    const q = Math.round(clamped * steps) / steps
    // ширина поменялась (окно растянули) — шаг другой, пишем заново
    if (q === last && steps === lastSteps) return null
    last = q
    lastSteps = steps
    return q
  }
}

/** Ширина элемента без чтения раскладки на каждом кадре: меряет `ResizeObserver`. */
export function watchWidth(el: Element): { width: () => number; stop: () => void } {
  let w = 0
  if (typeof ResizeObserver === 'undefined') return { width: () => w, stop: () => {} }
  const ro = new ResizeObserver((entries) => {
    w = entries[0]?.contentRect.width ?? w
  })
  ro.observe(el)
  return { width: () => w, stop: () => ro.disconnect() }
}
