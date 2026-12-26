import { expect, it } from 'vitest'
import { analyze } from './analysis'
import { localSync } from './pulse'
import { frameFeatures, SAMPLE_RATE } from './features'
import { barFeatures } from './structure'
import fixture from './pulse.fixture.json'

function signal(drift: number[], weights = [1, 1, 1, 1]) {
  const data = new Float32Array(SAMPLE_RATE * Math.max(14, 3 + Math.ceil(drift.length / 2)))
  const { firstMs, beatMs } = fixture
  for (let j = 0; j < drift.length; j++) {
    const sample = Math.round((firstMs + j * beatMs + drift[j]) * SAMPLE_RATE / 1000)
    for (let i = 0; i < .12 * SAMPLE_RATE; i++) {
      data[sample+i] = weights[j % 4] * Math.exp(-i / (.035 * SAMPLE_RATE)) * Math.sin(2 * Math.PI * 75 * i / SAMPLE_RATE)
    }
  }
  return data
}

function profile(drift: number[], weights = [1, 1, 1, 1]) {
  const { firstMs, beatMs } = fixture
  return barFeatures(frameFeatures(signal(drift, weights)), [0,1,2,3,4,5].map(i => firstMs + i * beatMs * 4), beatMs * 4).bars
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

it('не принимает серию далеко за окном ±145 мс за тишину и не возобновляет синхронизацию', () => {
  const steady = profile(new Array(20).fill(0))
  for (const offset of [170, 210, 240]) {
    const a = profile(new Array(20).fill(offset))
    expect(a.pulse).toEqual([0,0,0,0,0,-1])
    expect(localSync(a, steady, 0, 0, 5, 1)).toBe(false)
  }
})

it('на 64 ровных тактах и уходе на 119 мс общий темп остаётся 120, в финале синхронизация отключена', () => {
  const steady = profile(new Array(20).fill(0))
  for (const sign of [-1,1]) {
    const drift = [...new Array(64*4).fill(0), ...fixture.driftMs.map(d => d * sign), 119 * sign]
    const a = analyze(signal(drift), 'local:live')
    expect(a.bpm).toBeCloseTo(120, 1)
    expect(a.gridStable).toBe(true)
    expect(localSync(a.bars, steady, 0, 0, 4, 1)).toBe(true)
    expect(localSync(a.bars, steady, a.bars.energy.length - 4, 0, 4, 1)).toBe(false)
  }
})
