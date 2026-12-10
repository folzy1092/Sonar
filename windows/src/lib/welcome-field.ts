// Поле точек экрана приветствия (docs/ONBOARDING.md шаг 1): та же сетка и две волны от центра, что в заставке
// `index.html`, — один раз при появлении, потом точки стоят. «Меньше движения» — сразу стоят, без волн.
// Чистая математика без DOM; рисует `components/WelcomeField.svelte`.

/** Шаг сетки, px. */
export const FIELD_STEP = 16
/** За сколько волна доходит от центра до края, мс. */
export const WAVE_MS = 1150
/** Вторая волна идёт следом, мс. */
export const WAVE_GAP_MS = 240
/** Через сколько после начала всё стоит. */
export const FIELD_END_MS = WAVE_MS + WAVE_GAP_MS + 200
/** Яркость точки в покое. */
export const REST_ALPHA = 0.16

export interface Dot {
  x: number
  y: number
  /** Расстояние от центра. */
  d: number
  /** Направление от центра, рад. */
  a: number
}

export interface DotLook {
  x: number
  y: number
  size: number
  alpha: number
}

export const clamp01 = (v: number): number => Math.min(1, Math.max(0, v))

export function makeDots(w: number, h: number, step = FIELD_STEP): Dot[] {
  const cx = w / 2
  const cy = h / 2
  const dots: Dot[] = []
  for (let x = (w % step) / 2; x < w; x += step)
    for (let y = (h % step) / 2; y < h; y += step) dots.push({ x, y, d: Math.hypot(x - cx, y - cy), a: Math.atan2(y - cy, x - cx) })
  return dots
}

/** Радиус дальше которого точки гаснут: от центра до угла и ещё запас. */
export const reach = (w: number, h: number): number => Math.hypot(w, h) / 2 + 40

/** Докуда дошла волна через `ms` после старта: быстро и с замедлением к краю. */
export function waveRadius(ms: number, maxR: number): number {
  return (1 - (1 - clamp01(ms / WAVE_MS)) ** 3) * maxR
}

/**
 * Как выглядит точка. `ms` — время с появления экрана; `null` — покой (волн нет). Волна подбрасывает точку
 * наружу и делает крупнее и ярче, к краю экрана точки тускнеют.
 */
export function dotLook(dot: Dot, ms: number | null, maxR: number, step = FIELD_STEP): DotLook {
  const fade = clamp01(1 - (dot.d / maxR) * 0.6)
  if (ms === null || ms >= FIELD_END_MS) return { x: dot.x, y: dot.y, size: 1.4, alpha: REST_ALPHA * fade }
  const width = step * 1.8
  const r1 = waveRadius(ms, maxR)
  const r2 = waveRadius(ms - WAVE_GAP_MS, maxR)
  let b = 0
  if (r1 > 0) b += Math.exp(-(((dot.d - r1) / width) ** 2))
  if (ms > WAVE_GAP_MS && r2 > 0) b += Math.exp(-(((dot.d - r2) / width) ** 2))
  const off = b * step * 0.35
  return {
    x: dot.x + Math.cos(dot.a) * off,
    y: dot.y + Math.sin(dot.a) * off,
    size: 1.4 + b * 1.4,
    alpha: (REST_ALPHA * clamp01(ms / 200) + b * 0.8) * fade,
  }
}

/** Цвет из `getComputedStyle(...).color` («rgb(…)» или «rgba(…)»); не разобрался — светлый серый заставки. */
export function parseRgb(css: string): [number, number, number] {
  const m = /rgba?\(\s*(\d+)[,\s]+(\d+)[,\s]+(\d+)/.exec(css)
  return m ? [Number(m[1]), Number(m[2]), Number(m[3])] : [245, 245, 246]
}
