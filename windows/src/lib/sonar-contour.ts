// Две тонкие линии вокруг поля Sonar Mix. У каждой один S-образный изгиб.
// Половина толщины задается только в опорных точках: оба конца сходятся без маски или blur.
const unit = (value: number) => Number.isFinite(value) ? Math.min(1, Math.max(0, value)) : 0

export function sonarContour(w: number, h: number, t: number, mid: number, hover: number, pointerY: number, echo: boolean) {
  const phase = Number.isFinite(t) ? (t % (Math.PI * 2 / 0.85)) * 0.85 : 0
  const p = phase + (echo ? -0.75 : 0.35)
  const strength = unit(hover)
  const cy = h / 2
  // Предел свой, а не множитель амплитуды точек (тот доходит до ×3.6).
  const span = Math.min(h, w * 0.72)
  const lift = span * (0.36 + 0.07 * Math.sin(p) + 0.39 * unit(mid)) * (echo ? 0.93 : -1)
  const shift = (unit(pointerY / h) - 0.5) * span * 0.17 * strength
  const pad = Math.min(5, w * 0.025)
  const length = w - 2 * pad
  return {
    x0: pad, x3: w - pad, cy,
    x1: pad + length * (0.32 + 0.015 * Math.sin(p)), y1: cy + shift + lift,
    x2: pad + length * (0.67 + 0.015 * Math.cos(p)), y2: cy + shift - lift,
    halfControl: Math.min(echo ? 0.72 : 0.86, span * 0.04),
    alpha: (echo ? 0.19 : 0.26) + 0.07 * strength,
  }
}
