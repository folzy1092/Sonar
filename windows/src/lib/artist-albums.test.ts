import { describe, expect, it } from 'vitest'
import type { Album } from './api'
import { groupAlbums } from './artist-albums'

const al = (ref: string, title: string, over: Partial<Album> = {}): Album => ({
  ref,
  title,
  artist: 'A',
  artists: [],
  cover_url: null,
  year: 2020,
  track_count: 10,
  url: null,
  ...over,
})

describe('groupAlbums', () => {
  const album = { kind: 'album' as const }

  it('убирает дубли: заголовок без регистра и пробелов по краям, вид, год и число треков те же — остаётся первый', () => {
    const r = groupAlbums([al('1', 'Utopia', album), al('2', '  utopia ', album), al('3', 'UTOPIA', album)])
    expect(r.albums.map((x) => x.ref)).toEqual(['1'])
  })

  it('разное число треков или год — не дубли', () => {
    const r = groupAlbums([
      al('1', 'Utopia', album),
      al('2', 'Utopia', { ...album, track_count: 19 }),
      al('3', 'Utopia', { ...album, year: 2023 }),
    ])
    expect(r.albums.map((x) => x.ref)).toEqual(['1', '2', '3'])
  })

  it('разный kind — не дубли', () => {
    const r = groupAlbums([al('1', 'Utopia', { kind: 'album' }), al('2', 'Utopia', { kind: 'compilation' })])
    expect(r.albums.map((x) => x.ref)).toEqual(['1', '2'])
  })

  it('без kind одинаковые релизы не склеиваются', () => {
    const r = groupAlbums([al('1', 'Utopia'), al('2', 'Utopia'), al('3', 'Utopia', { kind: null })])
    expect(r.albums.map((x) => x.ref)).toEqual(['1', '2', '3'])
  })

  it('track_count 0 (YouTube Music) — не склеиваются, даже со kind', () => {
    const r = groupAlbums([al('1', 'Utopia', { ...album, track_count: 0 }), al('2', 'Utopia', { ...album, track_count: 0 })])
    expect(r.albums.map((x) => x.ref)).toEqual(['1', '2'])
  })

  it('single и ep уходят в singles, album и compilation остаются в albums', () => {
    const r = groupAlbums([
      al('1', 'A', { kind: 'album' }),
      al('2', 'B', { kind: 'single', track_count: 1 }),
      al('3', 'C', { kind: 'ep', track_count: 5 }),
      al('4', 'D', { kind: 'compilation' }),
    ])
    expect(r.albums.map((x) => x.ref)).toEqual(['1', '4'])
    expect(r.singles.map((x) => x.ref)).toEqual(['2', '3'])
  })

  it('без kind всё в albums', () => {
    const r = groupAlbums([al('1', 'A'), al('2', 'B', { kind: null }), al('3', 'C')])
    expect(r.albums).toHaveLength(3)
    expect(r.singles).toEqual([])
  })

  it('порядок сохраняется в обеих группах', () => {
    const r = groupAlbums([
      al('1', 'S1', { kind: 'single', track_count: 1 }),
      al('2', 'A1'),
      al('3', 'S2', { kind: 'ep', track_count: 4 }),
      al('4', 'A2'),
    ])
    expect(r.albums.map((x) => x.ref)).toEqual(['2', '4'])
    expect(r.singles.map((x) => x.ref)).toEqual(['1', '3'])
  })

  it('пусто — две пустые группы', () => {
    expect(groupAlbums([])).toEqual({ albums: [], singles: [] })
  })
})
