import { describe, expect, it } from 'vitest'
import { aheadFull, aheadSeconds, evictRange, seekPlan } from './window'

describe('окно буфера', () => {
  it('вперёд — по битрейту в пределах 10…60 с', () => {
    expect(aheadSeconds(0)).toBe(10)
    expect(aheadSeconds(16_000)).toBe(60) // 128 кбит/с
    expect(aheadSeconds(1_200_000)).toBe(10) // FLAC 24/96
    expect(aheadSeconds(200_000)).toBeCloseTo((6 << 20) / 200_000, 6)
    expect(aheadFull(70, 10, 60)).toBe(true)
    expect(aheadFull(69, 10, 60)).toBe(false)
  })

  it('позади держим 20 с и чистим пачкой', () => {
    expect(evictRange([], 100)).toBeNull()
    expect(evictRange([[0, 200]], 25)).toBeNull()
    expect(evictRange([[0, 200]], 35)).toEqual([0, 15])
    expect(evictRange([[80, 200]], 105)).toBeNull()
    expect(evictRange([[80, 200]], 85, true)).toEqual([80, 83])
  })

  it('план перемотки', () => {
    const r = [[0, 30], [100, 140]] as const
    expect(seekPlan(10, r, true)).toBe('buffered')
    expect(seekPlan(120, r, false)).toBe('buffered')
    expect(seekPlan(35, r, true)).toBe('wait')
    expect(seekPlan(35, r, false)).toBe('jump')
    expect(seekPlan(60, r, true)).toBe('jump')
  })
})
