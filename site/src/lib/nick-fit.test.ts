import { describe, expect, it } from 'vitest'
import { nickFitScale, nickMinScale } from './nick-fit'

describe('nickFitScale', () => {
  it('leaves a nick that fits alone', () => {
    expect(nickFitScale(300, 280, 6, 56)).toBe(1)
    expect(nickFitScale(300, 300.4, 6, 56)).toBe(1)
  })

  it('shrinks a wide nick so it fits in one line', () => {
    const s = nickFitScale(300, 600, 6, 56)
    expect(s).toBeLessThan(0.5)
    expect(600 * s).toBeLessThanOrEqual(300)
  })

  it('lets a short nick shrink down to a quarter of the size', () => {
    expect(nickFitScale(100, 300, 8, 56)).toBeCloseTo((100 / 300) * 0.98, 2)
    expect(nickFitScale(100, 900, 8, 56)).toBe(0.25)
  })

  it('keeps a long nick from going tiny: the caller wraps it instead', () => {
    expect(nickFitScale(100, 2000, 30, 56)).toBe(0.5)
    expect(nickMinScale(30, 20)).toBe(0.7)
  })

  it('ignores a box or a measurement that is not there yet', () => {
    expect(nickFitScale(0, 300, 6, 56)).toBe(1)
    expect(nickFitScale(300, 0, 6, 56)).toBe(1)
  })
})
