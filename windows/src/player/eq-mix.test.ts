import { describe, expect, it } from 'vitest'
import { mixGains, startMix } from './eq-mix'

describe('Y05 · сравнение кривых', () => {
  const original = [0, .1, -2.2, 1.3, -.1, 5, 6, 4, -5, 8, -12, 12]
  it('отмена сохраняет исходные значения и контекст даже после замены обеих сторон', () => {
    const gains = original.slice()
    const mix = startMix(gains, 'Свой', 42, 'a')
    gains.fill(0)
    mix.A.gains.fill(12)
    mix.B.gains.fill(-12)
    expect(mix.original).toEqual(original)
    expect(mix.revision).toBe(42)
    expect(mix.entry).toBe('a')
  })
  it('все 12 полос возвращаются к точным краям без дрейфа на повторных проходах', () => {
    const mix = startMix(original, 'A', 1, 3)
    mix.B.gains = original.map(g => -g)
    for (let i = 0; i <= 100; i++) {
      mixGains(mix, i).forEach((g, k) => expect(g).toBeCloseTo(original[k] * (1 - i / 50), 8))
    }
    expect(mixGains(mix, 100)).toEqual(mix.B.gains)
    expect(mixGains(mix, 0)).toEqual(original)
    expect(mixGains(mix, 150)).toEqual(mix.B.gains)
    expect(mixGains(mix, NaN)).toEqual(original)
  })
})
