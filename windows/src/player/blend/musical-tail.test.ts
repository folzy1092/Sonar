import { expect, it } from 'vitest'
import { analyze, type BlendAnalysis } from './analysis'
import { SAMPLE_RATE } from './features'
import { plan, type PlanOpts } from './planner'
import { analyzeBlendTail, fitsBlendMaterial } from './tail'

const opts: PlanOpts = { type: 'auto', timing: { mode: 'auto' }, lengthSec: 16, cutSec: 8,
  tempoTolPct: 6, keyShift: true, rateA: 1, rateB: 1, linkedA: false, linkedB: false }

function sample(ref: string, seconds: number, level: number, fade = false) {
  const n = Math.round(seconds * SAMPLE_RATE)
  const signal = Float32Array.from({ length: n }, (_, i) =>
    level * Math.sin(i * 2 * Math.PI * 220 / SAMPLE_RATE) * (fade ? (1 - i / n) ** 2 : 1))
  return analyze(signal, ref)
}

function steady(ref: string): BlendAnalysis {
  const fill = (value: number) => Array(64).fill(value)
  return { version: 1, ref, startMs: 0, durationMs: 128000, endMs: 128000, bpm: 120, bpmConf: .9,
    beatMs: 500, firstBeatMs: 0, downbeat: 0, gridStable: true, key: null, keyConf: 0, loudness: -12,
    bars: { energy: fill(.7), low: fill(.7), mid: fill(.3), onsets: fill(.7) }, phrases: [{ bar: 0, kind: 'body' }] }
}

it('тихая ровная запись, затухание и громкий конец не получают выдуманную паузу', () => {
  const quiet = sample('quiet', 8, .00001)
  const fade = sample('fade', 8, .7, true)
  const loud = sample('loud', 8, .8)
  expect(quiet.endMs).toBeGreaterThan(7900)
  expect(fade.endMs).toBeLessThan(quiet.endMs)
  expect(loud.endMs).toBeGreaterThan(7900)
  for (const a of [quiet, fade, loud]) {
    expect(analyzeBlendTail(a).coda).toBeUndefined()
    for (const p of plan(a, loud, opts)) {
      expect(p.inMs).toBeGreaterThanOrEqual(0)
      expect(p.outMs).toBeGreaterThanOrEqual(0)
      expect(p.endAMs).toBeLessThanOrEqual(a.durationMs - 300)
    }
  }
})

it('два джингла переходят по EOF, тишина после короткой записи не удлиняет её', () => {
  const one = sample('one', .4, .6)
  const two = sample('two', .8, .3)
  expect(plan(one, two, opts)).toEqual([])
  expect(plan(two, one, opts)).toEqual([])
  const a = steady('a')
  const short = { ...steady('short'), endMs: 2000, durationMs: 30000 }
  expect(fitsBlendMaterial(a, short, 100000, 120000, 0, 4000, true)).toBe(false)
  expect(fitsBlendMaterial(a, short, 100000, 120000, -1, 1000, true)).toBe(false)
  expect(plan(a, short, opts)).toEqual([])
})

it('оставляет место после авторской паузы и запас до громкого EOF', () => {
  const a = steady('a'), b = steady('b')
  a.sections = [{ bar: 52, role: 'break', confidence: .8 }, { bar: 60, role: 'outro', confidence: .8 }]
  const plans = plan(a, b, opts)
  expect(plans.length).toBeGreaterThan(0)
  for (const p of plans) {
    expect(p.outMs).toBeGreaterThanOrEqual(120000)
    expect(p.endAMs + (p.kind === 'echo' ? 1000 : 0)).toBeLessThanOrEqual(a.durationMs - 300)
  }
  a.sections[1].bar = 63
  expect(plan(a, b, opts)).toEqual([])
  a.sections[0].confidence = .3
  expect(plan(a, b, opts).length).toBeGreaterThan(0)
})
