import { describe, expect, it } from 'vitest'
import fixture from './duo-mix.fixture.json'
import { duoKey, duoMix, duoSeed, fnv1a, PER_ARTIST, rng, type DuoInput } from './duo-mix'

const cases = fixture.cases as unknown as { name: string; input: DuoInput; expect: string[] }[]

describe('duo-mix: общий пример с iPhone', () => {
  it.each(fixture.hash)('fnv1a($s)', ({ s, h }) => expect(fnv1a(s)).toBe(h))

  it('mulberry32', () => {
    const next = rng(fixture.rng.seed)
    expect(fixture.rng.first.map(() => next())).toEqual(fixture.rng.first)
  })

  it('сид не зависит от порядка и регистра ников', () => {
    const { day, a, b, expect: want } = fixture.seed
    expect(duoSeed(day, a, b)).toBe(want)
    expect(duoSeed(day, b.toUpperCase(), a)).toBe(want)
  })

  it.each(cases)('$name', ({ input, expect: want }) => {
    expect(duoMix(input).map((t) => t.ref)).toEqual(want)
  })
})

describe('duo-mix: свойства', () => {
  const base = cases[0].input

  it('у друга с той же парой и теми же входами — тот же порядок', () => {
    const mirrored = { ...base, me: base.friend, friend: base.me.toUpperCase() }
    expect(duoMix(mirrored).map((t) => t.ref)).toEqual(duoMix(base).map((t) => t.ref))
  })

  it('порядок входных списков ничего не меняет', () => {
    const flipped = { ...base, mine: [...base.mine].reverse(), theirs: [...base.theirs].reverse(), extra: [...base.extra].reverse() }
    expect(duoMix(flipped)).toEqual(duoMix(base))
  })

  it('другой день — другой порядок', () => {
    expect(duoMix({ ...base, day: '2026-12-02' }).map((t) => t.ref)).not.toEqual(duoMix(base).map((t) => t.ref))
  })

  it('«Никогда» и повторы ref не попадают', () => {
    const mix = duoMix({ ...base, never: ['КИНО'], mine: [...base.mine, ...base.mine] })
    expect(mix.some((t) => duoKey(t.artist) === 'кино')).toBe(false)
    expect(new Set(mix.map((t) => t.ref)).size).toBe(mix.length)
  })

  it('общий трек идёт первым, от исполнителя не больше четырёх, размер ограничен', () => {
    expect(duoMix(base).slice(0, 3).map((t) => t.artist)).toContain('Кино')
    const big = duoMix(cases[2].input, 12)
    expect(big).toHaveLength(12)
    const per = new Map<string, number>()
    for (const t of duoMix(cases[2].input)) per.set(t.artist, (per.get(t.artist) ?? 0) + 1)
    expect(Math.max(...per.values())).toBeLessThanOrEqual(PER_ARTIST)
  })
})
