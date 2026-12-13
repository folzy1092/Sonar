// Волна из точек в макете экранов на главной (`components/home/Shots.astro`): лента из кружков бежит слева направо.
// Только чистая функция; рисует `scripts/shots-wave.ts`. Нужна дёшево: сетка ~ 40×14, пара холстов.

const clamp01 = (v: number) => Math.min(1, Math.max(0, v))

/** Яркость точки сетки, 0…1 (от неё зависит радиус): `col` / `row` — клетка, `cols` / `rows` — размер сетки, `t` — секунды. */
export function waveLevel(col: number, row: number, cols: number, rows: number, t: number): number {
  if (cols < 2 || rows < 2) return 0
  const x = col / (cols - 1)
  const y = row / (rows - 1)
  const edge = Math.sin(Math.PI * x)
  const centre = 0.5 + 0.2 * Math.sin(x * Math.PI * 2.4 - t * 1.1) + 0.07 * Math.sin(x * 9 + t * 0.7)
  const half = 0.13 + 0.08 * (0.5 + 0.5 * Math.sin(x * 5 - t * 0.9))
  const ribbon = Math.max(0, 1 - Math.abs(y - centre) / half) ** 1.3
  // слабый фон из мелких точек, чтобы лента не висела в пустоте
  const haze = 0.12 * (0.5 + 0.5 * Math.sin(col * 1.7 + row * 2.3 + t * 0.8))
  return clamp01((ribbon + haze) * edge ** 0.6)
}
