import { describe, expect, it } from 'vitest'
import { sonarContour } from './sonar-contour'

describe('два контура Sonar Mix', () => {
  it('обе границы даже на пиках и у края курсора остаются в поле', () => {
    let overflow = 0
    for (const [w, h] of [[612, 226], [124, 170], [1550, 100], [18, 30], [1, 1]]) {
      for (const echo of [false, true]) for (const mid of [0, 0.5, 1]) for (const py of [-100, h / 2, h + 100]) {
        for (let t = 0; t < 8; t += 0.25) {
          const c = sonarContour(w, h, t, mid, 1, py, echo)
          for (let i = 0; i <= 50; i++) {
            const u = i / 50, v = 1 - u
            const x = (v ** 3) * c.x0 + 3 * v * u * (v * c.x1 + u * c.x2) + (u ** 3) * c.x3
            const y = (v ** 3 + u ** 3) * c.cy + 3 * v * u * (v * c.y1 + u * c.y2)
            const half = 3 * u * v * c.halfControl
            overflow = Math.max(overflow, -x, x - w, half - y, y + half - h)
          }
        }
      }
    }
    expect(overflow).toBe(0)
  })

  it('тонкий хвост с общими концами, а не дублированная геометрия', () => {
    const [a, b] = [false, true].map(echo => sonarContour(600, 200, 1, 0, 0, 0, echo))
    expect([a.x0, a.x3, a.cy]).toEqual([b.x0, b.x3, b.cy])
    expect(a.y1).toBeLessThan(a.cy)
    expect(b.y1).toBeGreaterThan(b.cy)
    expect(a.alpha).toBeGreaterThan(b.alpha)
    expect(b.halfControl).toBeLessThan(a.halfControl)
    expect(a.halfControl * 1.5).toBeLessThan(1.5)
  })

  it('отсутствие спектра, нулевой размер и значения за диапазоном безопасны', () => {
    expect(Object.values(sonarContour(0, 0, NaN, NaN, NaN, NaN, false)).every(Number.isFinite)).toBe(true)
    const peak = sonarContour(500, 140, 0, 1, 1, 140, true)
    expect(sonarContour(500, 140, 0, 4, 9, 1000, true)).toEqual(peak)
    expect(peak.y1).toBeGreaterThan(sonarContour(500, 140, 0, 0, 0, 140, true).y1)
  })
})
