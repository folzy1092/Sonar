import { describe, expect, it } from 'vitest'
import { FIELD_END_MS, REST_ALPHA, WAVE_MS, dotLook, makeDots, parseRgb, reach, waveRadius } from './welcome-field'

describe('поле точек приветствия', () => {
  it('сетка симметрична и точки не выходят за экран', () => {
    const dots = makeDots(160, 80)
    expect(dots.length).toBe(10 * 5)
    expect(dots.every((d) => d.x >= 0 && d.x <= 160 && d.y >= 0 && d.y <= 80)).toBe(true)
  })

  it('волна растёт от нуля до края и дальше не уходит', () => {
    const maxR = 500
    expect(waveRadius(0, maxR)).toBe(0)
    expect(waveRadius(WAVE_MS / 2, maxR)).toBeGreaterThan(waveRadius(100, maxR))
    expect(waveRadius(WAVE_MS * 3, maxR)).toBe(maxR)
  })

  it('в покое точка не сдвинута и тусклая; без времени и после конца анимации выглядит одинаково', () => {
    const [dot] = makeDots(100, 100)
    const rest = dotLook(dot, null, reach(100, 100))
    expect(rest.x).toBe(dot.x)
    expect(rest.y).toBe(dot.y)
    expect(rest.alpha).toBeLessThanOrEqual(REST_ALPHA)
    expect(dotLook(dot, FIELD_END_MS + 1, reach(100, 100))).toEqual(rest)
  })

  it('волна подсвечивает точки на своём радиусе, остальные остаются тусклыми', () => {
    const maxR = reach(400, 400)
    const dots = makeDots(400, 400)
    const ms = 400
    const r = waveRadius(ms, maxR)
    const onWave = dots.reduce((best, d) => (Math.abs(d.d - r) < Math.abs(best.d - r) ? d : best))
    const far = dots.reduce((best, d) => (d.d > best.d ? d : best))
    expect(dotLook(onWave, ms, maxR).alpha).toBeGreaterThan(0.3)
    expect(dotLook(far, ms, maxR).alpha).toBeLessThan(0.2)
  })

  it('цвет читается из rgb и rgba, мусор — запасной светлый', () => {
    expect(parseRgb('rgb(10, 20, 30)')).toEqual([10, 20, 30])
    expect(parseRgb('rgba(1,2,3,0.5)')).toEqual([1, 2, 3])
    expect(parseRgb('color(srgb 1 1 1)')).toEqual([245, 245, 246])
  })
})
