import { describe, expect, it } from 'vitest'
import { setHours, travelSet } from './travel-set'
import type { Track } from './api'

const tr = (ref: string, min = 30, available = true): Track => ({
  ref,
  title: ref,
  artist: 'A',
  artists: [],
  album: null,
  duration_ms: min * 60_000,
  cover_url: null,
  url: null,
  explicit: false,
  available,
})

describe('набор в дорогу', () => {
  it('чередует волну и Любимые, пока не наберётся время', () => {
    const set = travelSet([tr('w1'), tr('w2'), tr('w3')], [tr('l1'), tr('l2')], 1.5, new Set())
    expect(set.map((t) => t.ref)).toEqual(['w1', 'l1', 'w2'])
    expect(setHours(set)).toBe(1.5)
  })

  it('без скачанного, недоступного и повторов; кончилось одно — добирает из другого', () => {
    const set = travelSet([tr('w1'), tr('x', 30, false)], [tr('w1'), tr('l1'), tr('l2'), tr('l3')], 2, new Set(['l1']))
    expect(set.map((t) => t.ref)).toEqual(['w1', 'l2', 'l3'])
  })
})
