import { describe, expect, it } from 'vitest'
import fixture from './daily-capsule.fixture.json'
import { CAPSULE_SIZE, capsuleSeed, dailyCapsule, type CapsuleInput } from './daily-capsule'
import { duoKey } from './duo-mix'

const cases = fixture.cases as unknown as { name: string; input: CapsuleInput; expect: { ref: string; slot: string }[] }[]
const base = cases[0].input
const refs = (input: CapsuleInput) => dailyCapsule(input).map((i) => i.track.ref)

describe('daily-capsule: общий пример с iPhone', () => {
  it.each(cases)('$name', ({ input, expect: want }) => {
    expect(dailyCapsule(input).map((i) => ({ ref: i.track.ref, slot: i.slot }))).toEqual(want)
  })

  it('сид — только дата', () => expect(capsuleSeed('2026-12-03')).toBe('capsule|2026-12-03'))
})

describe('daily-capsule: свойства', () => {
  it('пять треков: два давних любимых, два от соседей, один случайный', () => {
    const slots = dailyCapsule(base).map((i) => i.slot)
    expect(slots).toEqual(['stale', 'stale', 'near', 'near', 'random'])
  })

  it('в течение дня не меняется, порядок входа не важен', () => {
    const flipped = { ...base, near: [...base.near].reverse(), pool: [...base.pool].reverse() }
    expect(refs(flipped)).toEqual(refs(base))
  })

  it('в полночь меняется', () => {
    expect(refs({ ...base, day: '2026-12-04' })).not.toEqual(refs(base))
  })

  it('исполнители не повторяются, пока хватает выбора', () => {
    const artists = dailyCapsule(base).map((i) => duoKey(i.track.artist))
    expect(new Set(artists).size).toBe(CAPSULE_SIZE)
  })

  it('«Никогда» не попадает ни в одну долю', () => {
    const never = ['Буерак', 'Molchat Doma', 'Radiohead']
    const got = dailyCapsule({ ...base, never }).map((i) => duoKey(i.track.artist))
    for (const n of never) expect(got).not.toContain(duoKey(n))
  })

  it('давние любимые берутся только из начала списка', () => {
    const window = new Set(base.stale.slice(0, 20).map((t) => t.ref))
    for (const day of ['2026-12-01', '2026-12-02', '2026-12-03', '2026-12-05']) {
      for (const i of dailyCapsule({ ...base, day })) if (i.slot === 'stale') expect(window.has(i.track.ref)).toBe(true)
    }
  })

  it('без треков — пусто', () => expect(dailyCapsule({ day: '2026-12-03', stale: [], near: [], pool: [], never: [] })).toEqual([]))
})
