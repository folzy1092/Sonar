import { expect, it } from 'vitest'
import { frameFeatures, SAMPLE_RATE } from './features'
import { barFeatures } from './structure'
import fixture from './pulse.fixture.json'

function profile(drift: number[], weights = [1, 1, 1, 1]) {
  const data = new Float32Array(SAMPLE_RATE * 14)
  const { firstMs, beatMs } = fixture
  for (let j = 0; j < drift.length; j++) {
    const sample = Math.round((firstMs + j * beatMs + drift[j]) * SAMPLE_RATE / 1000)
    for (let i = 0; i < .12 * SAMPLE_RATE; i++) {
      data[sample+i] = weights[j % 4] * Math.exp(-i / (.035 * SAMPLE_RATE)) * Math.sin(2 * Math.PI * 75 * i / SAMPLE_RATE)
    }
  }
  return barFeatures(frameFeatures(data), [0,1,2,3,4,5].map(i => firstMs + i * beatMs * 4), beatMs * 4).bars
}

it('локальное ускорение или замедление видно независимо от устойчивого начала', () => {
  for (const direction of [-1, 1]) {
    const a = profile(fixture.driftMs.map(t => t * direction))
    expect(a.pulse![0]).toBeGreaterThanOrEqual(90)
    expect(a.pulse![1]).toBeGreaterThanOrEqual(90)
    expect(a.pulse![3]).toBeLessThan(60)
    expect(a.pulse![4]).toBeGreaterThanOrEqual(0)
    expect(a.pulse![4]).toBeLessThan(20)
    expect(a.pulse![5]).toBe(-1)
  }
})

it('различает акценты на сильных и слабых долях, ровную бочку и отсутствие ритма', () => {
  for (const [weights, mask] of [[[1,.15,1,.15],5], [[.15,1,.15,1],10], [[1,1,1,1],15], [[0,0,0,0],0]] as const) {
    const { accents } = profile(new Array(20).fill(0), Array.from(weights))
    expect(accents).toEqual([mask,mask,mask,mask,mask,0])
  }
})
