import { expect, it } from 'vitest'
import type { BlendAnalysis } from './analysis'
import { plan, type BlendTiming } from './planner'
import fixture from './timing.fixture.json'

function track(ref: string, count: number, rhythm: number[]): BlendAnalysis {
  return {
    version: 1, ref, durationMs: count * 2000 + 1000, startMs: 0, endMs: count * 2000,
    bpm: 120, bpmConf: 0.9, beatMs: 500, firstBeatMs: 0, downbeat: 0, gridStable: true,
    key: 0, keyConf: 0.8, loudness: -10, bars: { energy: Array(count).fill(0.8), low: rhythm,
      mid: Array(count).fill(0.3), onsets: [...rhythm] }, phrases: [],
  }
}

for (const v of fixture.cases) {
  it(v.name, () => {
    const a = track('a', 112, v.fade ? [...Array<number>(104).fill(0.5), ...fixture.fade] : Array(112).fill(0.5))
    const b = track('b', 120, Array.from({ length: 120 }, (_, i) => v.longIntro && i < 30 ? 0.01 : 0.5))
    if (v.lateDrop) a.phrases.push({ bar: 102, kind: 'drop' })
    const timing: BlendTiming = v.mode === 'startBefore' ? { mode: 'startBefore', seconds: v.seconds! }
      : { mode: v.mode === 'auto' ? 'auto' : 'cutLimit' }
    const cutSec = v.cut ?? 30
    const plans = plan(a, b, {
      type: 'smooth', lengthSec: 8, cutSec, tempoTolPct: 8, keyShift: true,
      rateA: v.rateA ?? 1, rateB: 1, linkedA: false, linkedB: false, timing,
      vocalsA: v.vocals ? { confidence: 0.9, spans: [{ ...fixture.vocalEnd, role: 'main' }] } : undefined,
    })
    expect(plans.length).toBeGreaterThan(0)
    expect(plans[0].timingReason ?? null).toBe(v.expectedReason)
    if (v.outMs !== undefined) expect(plans[0].outMs).toBe(v.outMs)
    if (v.endAMs !== undefined) expect(plans[0].endAMs).toBe(v.endAMs)
    // «Начать за N с» может уйти от конца A дальше «Можно срезать», но начало B режет только он
    expect(plans.every((p) => p.cutInMs <= cutSec * 1000)).toBe(true)
    if (v.mode !== 'startBefore') expect(plans.every((p) => p.cutOutMs <= cutSec * 1000)).toBe(true)
  })
}
