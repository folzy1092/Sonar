import { describe, expect, it } from 'vitest'
import type { ReleaseItem } from './api'
import { groupKnown, groupMarks, groupReleases } from './release-groups'
import fixture from './release-groups.fixture.json'

const items = fixture.items as unknown as ReleaseItem[]

describe('новинки пачкой (общий пример с iPhone)', () => {
  it('альбом из 8 треков — одна запись, синглы — свои, SoundCloud за день — одна', () => {
    const groups = groupReleases(items)
    expect(groups.map(({ key, kind, ref, title, count }) => ({ key, kind, ref, title, count }))).toEqual(fixture.groups)
  })

  it('дописанный в альбом трек о том же альбоме не напоминает', () => {
    const [album] = groupReleases(items)
    const known = new Set(groupMarks(album))
    const later = groupReleases([
      ...items,
      { ...items[1], ref: 'ym:1999', title: 'Бонус', track: { ...items[1].track!, ref: 'ym:1999' } },
    ])[0]
    expect(later.count).toBe(9)
    expect(groupKnown(later, known)).toBe(true)
  })

  it('старая память по ref тоже узнаёт запись', () => {
    const day = groupReleases(items).find((g) => g.kind === 'tracks')!
    expect(groupKnown(day, new Set(['sc:500', 'sc:501', 'sc:502']))).toBe(true)
    expect(groupKnown(day, new Set(['sc:500']))).toBe(false)
  })
})
