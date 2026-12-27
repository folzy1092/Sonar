import { expect, it, vi } from 'vitest'
import type { BlendAnalysis } from './analysis'
import { makeFixedTempoTarget } from './fixed-tempo'
import { pickFixedTempoTracks, TEMPO_PREFETCH } from './fixed-tempo-wave'

function data(ref: string, bpm = 150, gridStable = true): BlendAnalysis {
  return { ref, bpm, bpmConf: 0.9, gridStable, bars: { energy: [0.7], low: [0.6], mid: [0.5], onsets: [0.5] } } as BlendAnalysis
}
const seed = data('seed')
const target = makeFixedTempoTarget(seed, 1)!
const row = (ref: string) => ({ ref })

it('starts with the first verified partial result, skipping duplicates, blocked and half-time tracks', async () => {
  const sources = new Map([
    ['half', data('half', 75)],
    ['a', data('a', 145)],
    ['b', data('b', 156)],
    ['unstable', data('unstable', 150, false)],
    ['wrong-ref', data('b', 150)],
    ['c', data('c', 157)],
  ])
  const analysis = vi.fn(async (ref: string) => sources.get(ref) ?? null)
  const out = await pickFixedTempoTracks({
    target, seed, items: ['seed', 'half', 'a', 'a', 'blocked', 'unstable', 'wrong-ref', 'b', 'c'].map(row),
    seen: new Set(['seed']), canUse: (item) => item.ref !== 'blocked', analysis, currentRun: () => true,
  })
  expect(out).toEqual(['a', 'unstable'].map(row))
  expect(analysis.mock.calls.map(([r]) => r)).toEqual(['half', 'a', 'unstable'])
})

it('stops issuing probes when the selection became stale and discards results already in flight', async () => {
  let live = true
  const analysis = vi.fn(async (ref: string) => {
    live = false
    return data(ref)
  })
  const out = await pickFixedTempoTracks({
    target, seed, items: ['a', 'b', 'c', 'd', 'e'].map(row), seen: new Set(),
    canUse: () => true, analysis, currentRun: () => live,
  })
  expect(analysis).toHaveBeenCalledTimes(TEMPO_PREFETCH)
  expect(out).toEqual([])
})

it('does not silently fill or try the whole catalog when no verified candidate fits', async () => {
  const items = Array.from({ length: 50 }, (_, i) => row(String(i)))
  const analysis = vi.fn(async (ref: string) => data(ref, 65))
  const seen = new Set<string>()
  const request = { target, seed, items, seen, canUse: () => true, analysis, currentRun: () => true }
  expect(await pickFixedTempoTracks(request)).toEqual([])
  expect(analysis).toHaveBeenCalledTimes(12)
  await pickFixedTempoTracks(request)
  expect(analysis.mock.calls.at(12)).toEqual(['12', expect.any(AbortSignal)])
})

it.each([0.1, 0.9])('keeps the seed character through ten transitions at energy %s', async energy => {
  const sample = (ref: string, bpm: number, level: number) => ({
    ...data(ref, bpm), bars: { energy: [level], low: [level], mid: [level], onsets: [level] },
  }) as BlendAnalysis
  const seed = sample('start', 145, energy)
  const target = makeFixedTempoTarget(seed, 1)!
  let current = sample('previous', 151, energy)
  const seen = new Set<string>()
  for (let i = 0; i < 10; ++i) {
    const candidates = [sample('wrong' + i, 145, 1 - energy), sample('similar' + i, 155, energy), sample('half' + i, 75, energy)]
    const out = await pickFixedTempoTracks({ seed, target, current, items: candidates, seen,
      analysis: async ref => candidates.find(a => a.ref === ref)!, canUse: () => true, currentRun: () => true })
    expect(out.map(track => track.ref)).toEqual(['similar' + i])
    current = out[0]
  }
})

it('prefers closer percussion over recommendation order and skips mismatched analysis', async () => {
  const first = data('first')
  first.bars.onsets = [0.05]
  const candidates = [first, data('second'), data('third')]
  const out = await pickFixedTempoTracks({ seed, target, items: candidates, seen: new Set(),
    analysis: async ref => ref === 'third' ? data('wrong') : candidates.find(a => a.ref === ref)!,
    canUse: () => true, currentRun: () => true })
  expect(out.map(track => track.ref)).toEqual(['second', 'first'])
})

it('сверяет вторую рекомендацию с первой, даже когда обе близки к ориентиру', async () => {
  const origin = data('start', 120)
  const choose = (bpms: number[]) => pickFixedTempoTracks({
    target: makeFixedTempoTarget(origin, 1), seed: origin, items: bpms.map(String).map(row),
    seen: new Set(), canUse: () => true, currentRun: () => true,
    analysis: async ref => data(ref, Number(ref)),
  })
  expect(await choose([98, 148])).toEqual([row('98')])
  expect(await choose([98, 148, 97])).toEqual([row('98'), row('97')])
})

it.each([0.1, 0.9])('100 переходов без накопления дрейфа и без привязки к личной скорости при уровне %s', async energy => {
  const sample = (ref: string, bpm: number, level: number) => ({
    ...data(ref, bpm), bars: { energy: [level], low: [level], mid: [level], onsets: [level] },
  }) as BlendAnalysis
  const seed = sample('sc:B', 145, energy)
  // Настройки звучания могли изменить эффективный темп, ориентир остаётся естественным.
  const target = makeFixedTempoTarget(seed, 0.7)
  let current = sample('previous', 151, energy)
  const seen = new Set<string>()
  for (let i = 0; i < 100; i++) {
    const source = i % 2 ? 'sc:' : 'ym:'
    const close = sample(source + i, 155, energy)
    const drift = sample('drift' + i, 145, energy < 0.5 ? 0.36 : 0.64)
    const candidates = [sample('half' + i, 75, energy), drift, close]
    const accepted = await pickFixedTempoTracks({
      seed, target, current, items: candidates, seen, canUse: () => true, currentRun: () => true,
      analysis: async ref => candidates.find(x => x.ref === ref)!,
    })
    expect(accepted.map(x => x.ref)).toEqual([close.ref])
    current = close
  }
})

it('не ждёт неотменяемую пробу после первого совпадения', async () => {
  vi.useFakeTimers()
  try {
    const seen = new Set<string>()
    const pending = pickFixedTempoTracks({
      seed, items: ['fast', 'stalled'].map(row), seen, canUse: () => true, currentRun: () => true,
      analysis: async ref => ref === 'fast' ? data(ref) : new Promise(() => {}),
    })
    await vi.advanceTimersByTimeAsync(350)
    expect(await pending).toEqual([row('fast')])
    expect([...seen]).toEqual(['fast'])
  } finally { vi.useRealTimers() }
})

it('не использует ориентир A в очереди B', async () => {
  const analysis = vi.fn(async (ref: string) => data(ref))
  expect(await pickFixedTempoTracks({
    seed: data('B'), target: makeFixedTempoTarget(data('A'), 1), items: [row('x')], seen: new Set(),
    canUse: () => true, currentRun: () => true, analysis,
  })).toEqual([])
  expect(analysis).not.toHaveBeenCalled()
})
