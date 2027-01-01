// Плавный выход скорости после сведения (баг владельца 2026-12-12): когда плеер забирает у контроллера
// скорость дека, она не прыгает на скорость из меню, а за ~1,5 с «съезжает» к ней, как у пластинки.

/** Сколько длится выезд, мс. */
export const GLIDE_MS = 1500
/** Шаг таймера, мс (кадры не годятся: окно может быть в трее). */
export const GLIDE_STEP_MS = 40
/** Разница скоростей меньше этого — глайд не нужен, ставим сразу. */
export const GLIDE_MIN_DIFF = 0.01

/** Скорость через `elapsedMs` от начала глайда: ease-out (быстро в начале, мягко у цели). */
export function glideRate(from: number, to: number, elapsedMs: number, durationMs = GLIDE_MS): number {
  const k = Math.min(1, Math.max(0, elapsedMs / durationMs))
  if (k >= 1) return to
  return from + (to - from) * (1 - (1 - k) ** 3)
}

/** Нужен ли глайд между этими скоростями. */
export const needsGlide = (from: number, to: number) => Math.abs(from - to) > GLIDE_MIN_DIFF

/** Что сделать со скоростью дека, когда плеер её выставляет (`applySpeed`). */
export type SpeedStep = 'set' | 'glide' | 'keep'

/**
 * Выезд скорости не должен рваться прыжком (обрыв звука на передаче дека, 1.0.1): когда выезд уже идёт, а цель
 * поменялась — например, приехал свой звук трека B, — плавный выезд идёт дальше от текущей скорости к новой цели.
 * `going` — цель идущего выезда (`null` — выезда нет), `wantGlide` — вызов просит выезд (конец сведения).
 */
export function planSpeed(current: number, target: number, going: number | null, wantGlide: boolean, paused: boolean): SpeedStep {
  if (going !== null) {
    if (Math.abs(going - target) < 1e-9) return 'keep'
    return !paused && needsGlide(current, target) ? 'glide' : 'set'
  }
  return wantGlide && !paused && needsGlide(current, target) ? 'glide' : 'set'
}

/**
 * При текущей и целевой скорости 1× оставляем режим дека. Chromium даже на 1× переключает
 * обработку между прямым выводом и ресемплингом при смене `preservesPitch`. Если текущая
 * или целевая скорость отличается от 1×, обновляем связь тона и во время выезда (`keep`).
 */
export function syncSpeedFlags(
  el: Pick<HTMLMediaElement, 'preservesPitch' | 'defaultPlaybackRate' | 'playbackRate'>,
  preserve: boolean,
  rate: number,
) {
  if ((el.playbackRate !== 1 || rate !== 1) && el.preservesPitch !== preserve) el.preservesPitch = preserve
  if (el.defaultPlaybackRate !== rate) el.defaultPlaybackRate = rate
}
