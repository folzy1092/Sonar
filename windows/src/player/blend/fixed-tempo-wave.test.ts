import { expect, it, vi } from 'vitest'
import type { BlendAnalysis } from './analysis'
import { pickFixedTempoTracks, TEMPO_PREFETCH } from './fixed-tempo-wave'

function data(ref: string, bpm = 150, gridStable = true): BlendAnalysis {
  return { ref, bpm, bpmConf: 0.9, gridStable, bars: { energy: [0.7], low: [0.6], mid: [0.5], onsets: [0.5] } } as BlendAnalysis
}
const seed = data('seed')
const row = (ref: string) => ({ ref })

it('uses natural tempo and accepts weak grids only with matching sound', async () => {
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
    seed, items: ['seed', 'half', 'a', 'a', 'blocked', 'unstable', 'wrong-ref', 'b', 'c'].map(row),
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
    seed, items: ['a', 'b', 'c', 'd', 'e'].map(row), seen: new Set(),
    canUse: () => true, analysis, currentRun: () => live,
  })
  expect(analysis).toHaveBeenCalledTimes(TEMPO_PREFETCH)
  expect(out).toEqual([])
})

it('does not silently fill or try the whole catalog when no verified candidate fits', async () => {
  const items = Array.from({ length: 50 }, (_, i) => row(String(i)))
  const analysis = vi.fn(async (ref: string) => data(ref, 65))
  const seen = new Set<string>()
  const request = { seed, items, seen, canUse: () => true, analysis, currentRun: () => true }
  expect(await pickFixedTempoTracks(request)).toEqual([])
  expect(analysis).toHaveBeenCalledTimes(12)
  await pickFixedTempoTracks(request)
  expect(analysis.mock.calls.at(12)).toEqual(['12'])
})


it.each([0.12, 0.88])('holds the original character through ten transitions (%s)', async (weight) => {
  function recording(ref: string, bpm: number, beat = weight) {
    const a = data(ref, bpm)
    a.bars = { energy: [0.7], low: [beat], mid: [1 - beat], onsets: [beat] }
    return a
  }
  const seed = recording('start', 145)
  let current = recording('previous', 151)
  for (let n = 0; n < 10; n++) {
    const next = recording('next' + n, 155 + n % 2)
    const options = [recording('wrong' + n, 145, 1 - weight), recording('half' + n, 75), next]
    const out = await pickFixedTempoTracks({ seed, current, items: options, seen: new Set(),
      canUse: () => true, analysis: async ref => options.find(a => a.ref === ref)!, currentRun: () => true })
    expect(out).toEqual([next])
    current = next
  }
})

it('ranks sound first without BPM and rejects missing evidence', async () => {
  const initial = data('initial', 0, false)
  const near = data('near', 0, false), far = data('far', 145)
  far.bars.onsets = [0.2]
  const items = [far, near]
  const request = { seed: initial, items, seen: new Set<string>(), canUse: () => true,
    analysis: async (ref: string) => items.find(a => a.ref === ref)!, currentRun: () => true }
  expect(await pickFixedTempoTracks(request)).toEqual([near, far])
  initial.bars.energy = []
  expect(await pickFixedTempoTracks(request)).toEqual([])
})
