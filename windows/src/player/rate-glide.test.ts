import { describe, expect, it } from 'vitest'
import { GLIDE_MS, glideRate, needsGlide } from './rate-glide'

describe('глайд скорости после сведения', () => {
  it('начало — старая скорость, конец и дальше — цель', () => {
    expect(glideRate(1.12, 1, 0)).toBeCloseTo(1.12, 9)
    expect(glideRate(1.12, 1, GLIDE_MS)).toBe(1)
    expect(glideRate(1.12, 1, GLIDE_MS * 3)).toBe(1)
  })

  it('ease-out: на полпути уже больше половины пути, и всегда монотонно', () => {
    expect(glideRate(1, 2, GLIDE_MS / 2)).toBeGreaterThan(1.5)
    let prev = 1
    for (let ms = 0; ms <= GLIDE_MS; ms += 40) {
      const r = glideRate(1, 2, ms)
      expect(r).toBeGreaterThanOrEqual(prev)
      prev = r
    }
    // вниз — зеркально
    expect(glideRate(2, 1, GLIDE_MS / 2)).toBeLessThan(1.5)
  })

  it('отрицательное время — как начало', () => {
    expect(glideRate(1.2, 1, -100)).toBeCloseTo(1.2, 9)
  })

  it('микро-разница скоростей — без глайда', () => {
    expect(needsGlide(1, 1)).toBe(false)
    expect(needsGlide(1.005, 1)).toBe(false)
    expect(needsGlide(1.12, 1)).toBe(true)
  })
})
