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

it('keeps recommendations only after checking their real grid and anchored tempo', async () => {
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
  expect(out).toEqual(['a', 'b', 'c'].map(row))
  expect(analysis.mock.calls.map(([r]) => r)).toEqual(['half', 'a', 'unstable', 'wrong-ref', 'b', 'c'])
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
  expect(analysis.mock.calls.at(12)).toEqual(['12'])
})
