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

it('сверяет источник и обложку, помнит оба ref и оставляет сомнительные совпадения', () => {
  const a = items[0]
  const b = { ...a, ref: 'sp:album:22' }
  const result = groupReleases([a, b])
  expect(result).toHaveLength(1)
  expect(groupKnown(result[0], new Set([b.ref]))).toBe(true)
  expect(groupMarks(result[0])).toContain(b.ref)
  for (const other of [{ ...b, cover_url: null }, { ...b, title: b.title + ' (Live)' },
    { ...b, released: '2026-11-10' }, { ...b, ref: 'ym:album:23' }]) {
    expect(groupReleases([a, other])).toHaveLength(2)
  }
})

it('не ставит дважды одну запись, но оставляет другую длительность', () => {
  const a = items.find(item => item.ref === 'sc:500')!
  const first = { ...a, track: { ...a.track!, duration_ms: 185000, album: null } }
  const second = { ...first, ref: 'ym:2', track: { ...first.track, ref: 'ym:2' } }
  expect(groupReleases([first, second])[0].count).toBe(1)
  expect(groupReleases([first, { ...second, track: { ...second.track, duration_ms: 189000 } }])[0].count).toBe(2)
})
