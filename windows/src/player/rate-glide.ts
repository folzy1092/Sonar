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
