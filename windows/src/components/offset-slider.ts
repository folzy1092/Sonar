// Ползунок смещения текста (docs/WINDOWS_CLIP_LYRICS_UI.md P1): шаги клавиш, перетаскивание с притяжением к нулю,
// границы. Значения — целые мс; чистая логика без DOM.

export interface OffsetRange {
  min: number
  max: number
  /** Шаг стрелок, кнопок «−» / «+» и сетка перетаскивания, мс. */
  step: number
  /** Шаг с Shift и PageUp / PageDown, мс. */
  big: number
}

export const LYRICS_OFFSET: OffsetRange = { min: -2000, max: 2000, step: 10, big: 100 }

/** В границы и в целые мс (−0 → 0). */
export const clampMs = (v: number, r: Pick<OffsetRange, 'min' | 'max'>) => Math.round(Math.min(r.max, Math.max(r.min, v))) || 0

/** Шаг от текущего значения: точность не теряется (37 мс + 10 → 47 мс), только границы. */
export const nudge = (v: number, delta: number, r: OffsetRange) => clampMs(v + delta, r)

/** Ответ на клавишу (стрелки, Shift — крупный шаг, PageUp/PageDown, Home/End); `null` — клавиша не наша. */
export function offsetKey(key: string, shift: boolean, v: number, r: OffsetRange): number | null {
  const step = shift ? r.big : r.step
  switch (key) {
    case 'ArrowRight':
    case 'ArrowUp':
      return nudge(v, step, r)
    case 'ArrowLeft':
    case 'ArrowDown':
      return nudge(v, -step, r)
    case 'PageUp':
      return nudge(v, r.big, r)
    case 'PageDown':
      return nudge(v, -r.big, r)
    case 'Home':
      return r.min
    case 'End':
      return r.max
  }
  return null
}

/** Доля дорожки (0…1) для значения. */
export const ratioOf = (v: number, r: Pick<OffsetRange, 'min' | 'max'>) => (clampMs(v, r) - r.min) / (r.max - r.min)

/** Значение под указателем: по сетке шага, рядом с нулём (`snap` мс) — ровно ноль. */
export function fromRatio(ratio: number, r: OffsetRange, snap = r.step * 3): number {
  const raw = r.min + Math.min(1, Math.max(0, ratio)) * (r.max - r.min)
  if (Math.abs(raw) <= snap) return 0
  return clampMs(Math.round(raw / r.step) * r.step, r)
}

/** «0 мс», «+250 мс», «−1 200 мс»: число без знака — в `unit` (перевод «{ms} мс»), знак — типографский минус. */
export function signedMs(v: number, unit: (abs: string) => string, locale?: string): string {
  const abs = unit(Math.abs(v).toLocaleString(locale))
  return v > 0 ? `+${abs}` : v < 0 ? `−${abs}` : abs
}
