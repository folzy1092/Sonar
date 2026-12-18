import { describe, expect, it } from 'vitest'
import type { BlendAnalysis } from './analysis'
import { analyzeBlendTail, type VocalTiming } from './tail'

function useBars(low: number[], stable = true): BlendAnalysis {
  return {
    version: 1, ref: 'sc:test', startMs: 0, durationMs: low.length * 2000 + 500,
    endMs: low.length * 2000, bpm: 120, bpmConf: 0.9, beatMs: 500,
    firstBeatMs: 0, downbeat: 0, gridStable: stable, key: null, keyConf: 0, loudness: -12,
    bars: { low, onsets: [...low], mid: low.map(() => 0.7), energy: low.map(() => 0.8) },
    phrases: [],
  }
}

const steady = (n: number) => Array<number>(n).fill(0.8)
const actualFade = [0.72, 0.59, 0.54, 0.48, 0.38, 0.27, 0.16, 0.09]

describe('analysis of the last bars', () => {
  it('distinguishes a fade (even if voice masks RMS) from the last stable beat and the end', () => {
    const tail = analyzeBlendTail(useBars([...steady(12), ...actualFade]))
    expect(tail).toEqual({ audibleEndMs: 40_000, fadeStart: { atMs: 24_000, confidence: 0.8 },
      lastBeat: { atMs: 28_000, confidence: 0.75 } })
    expect(tail.vocalEnd).toBeUndefined()
  })

  it('does not mistake a break before a returning beat for a fade', () => {
    const a = useBars([...steady(12), ...actualFade, ...steady(4)])
    expect(analyzeBlendTail(a).fadeStart).toBeUndefined()
    expect(analyzeBlendTail(a).lastBeat?.atMs).toBe(46_000)
  })

  it('excludes a late drop, a cut without a fade and an unstable grid', () => {
    const a = useBars([...steady(12), ...actualFade])
    const drop = { ...a, phrases: [{ bar: 18, kind: 'drop' as const }] }
    expect(analyzeBlendTail(drop).fadeStart).toBeUndefined()
    expect(analyzeBlendTail(useBars([...steady(12), 0.05, 0.04, 0.03, 0.02])).fadeStart).toBeUndefined()
    expect(analyzeBlendTail({ ...a, gridStable: false })).toEqual({ audibleEndMs: 40_000 })
  })

  it('requires complete trustworthy vocal evidence and corroborating rhythm for a coda', () => {
    const a = useBars(steady(20))
    const vocals: VocalTiming = { confidence: 0.95, spans: [
      { startMs: 500, endMs: 15_000, role: 'main' },
      { startMs: 21_500, endMs: 22_100, role: 'adlib' },
    ] }
    expect(analyzeBlendTail(a, vocals)).toMatchObject({
      vocalEnd: { atMs: 15_000, confidence: 0.95 },
      coda: { startMs: 16_000, endMs: 40_000, confidence: 0.85 },
    })
    expect(analyzeBlendTail(useBars([...steady(8), 0.15, ...steady(11)]), vocals).coda).toBeUndefined()
    expect(analyzeBlendTail(a, { ...vocals, spans: [{ startMs: 37_000, endMs: Infinity, role: 'main' }] }).vocalEnd).toBeUndefined()
  })
})
