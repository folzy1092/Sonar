import { describe, expect, it } from 'vitest'
import { fixedTempoRate, makeFixedTempoTarget, pitchAtUserRate } from './fixed-tempo'

const beat = (bpm: number, ref = String(bpm), bpmConf = 0.9, gridStable = true) => ({ ref, bpm, bpmConf, gridStable })

describe('fixed tempo scoped to the session', () => {
  it('takes effective tempo from the seed and never changes the target between ten tracks', () => {
    const target = makeFixedTempoTarget(beat(125, 'seed'), 1.2)!
    expect(target.bpm).toBe(150)
    expect(fixedTempoRate(target, beat(125, 'seed'))).toBe(1.2)
    for (const bpm of [145, 156, 149.7, 152, 144, 158, 143, 148, 155, 151]) {
      const rate = fixedTempoRate(target, beat(bpm))
      expect(rate).toBeCloseTo(150 / bpm, 12)
      expect(bpm * rate!).toBeCloseTo(150, 12)
    }
  })

  it('rejects uncertain grids, half tempo and correction beyond six percent', () => {
    const target = makeFixedTempoTarget(beat(150), 1)!
    expect(fixedTempoRate(target, beat(75))).toBeUndefined()
    expect(fixedTempoRate(target, beat(141))).toBeUndefined()
    expect(fixedTempoRate(target, beat(150 / 1.06))).toBeCloseTo(1.06, 12)
    expect(fixedTempoRate(target, beat(150 / 0.94))).toBeCloseTo(0.94, 12)
    expect(fixedTempoRate(target, beat(148, 'low', 0.55))).toBeUndefined()
    expect(makeFixedTempoTarget(beat(150, 'bad', 0.99, false), 1)).toBeUndefined()
    expect(makeFixedTempoTarget(beat(150), Infinity)).toBeUndefined()
  })

  it('keeps the selected pitch independent of the automatic tempo correction', () => {
    expect(pitchAtUserRate(false, 0.9, 3)).toBe(3)
    expect(pitchAtUserRate(true, 1.25, 0)).toBeCloseTo(12 * Math.log2(1.25), 9)
  })
})
