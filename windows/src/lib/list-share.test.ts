import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import type { Track } from './api'
import { LIST_TRACKS_MAX, listShareBody, listShareSource, listShareCode, listShareUrl, parseSnapshot, snapshotTracks, type ListKind } from './list-share'

interface Fixture {
  body: {
    name: string
    kind: ListKind
    title: string
    artist: string | null
    cover: string | null
    playlist_id?: string
    tracks: { ref: string; title: string; artist: string; duration_ms: number; cover_url: string | null }[]
    expect: unknown
  }[]
  links: { input: string; code: string | null }[]
  urls: { code: string; lang: string; url: string }[]
  snapshots: { name: string; raw: unknown; expect: unknown }[]
}

const fixture: Fixture = JSON.parse(readFileSync(new URL('../../../site/src/lib/list-share.fixture.json', import.meta.url), 'utf8'))

const track = (t: Fixture['body'][number]['tracks'][number]): Track => ({
  ...t,
  artists: [],
  album: null,
  url: null,
  explicit: false,
  available: true,
})

describe('list-share по общему примеру', () => {
  it.each(fixture.body)('тело: $name', (c) => {
    expect(listShareBody(c.kind, c.title, c.tracks.map(track), { artist: c.artist, cover: c.cover, playlistId: c.playlist_id })).toEqual(c.expect)
  })
  it.each(fixture.links)('код из «$input»', (c) => {
    expect(listShareCode(c.input)).toBe(c.code)
  })
  it.each(fixture.urls)('ссылка $lang', (c) => {
    expect(listShareUrl(c.code, c.lang)).toBe(c.url)
  })
  it.each(fixture.snapshots)('снимок: $name', (c) => {
    expect(parseSnapshot(c.raw)).toEqual(c.expect)
  })
})

describe('list-share', () => {
  it('режет до 200 треков и пишет, сколько было всего', () => {
    const many = Array.from({ length: 230 }, (_, i) => track({ ref: `ym:${i + 1}`, title: `T${i}`, artist: '', duration_ms: 1000, cover_url: null }))
    const body = listShareBody('playlist', 'Много', many)
    expect(body?.tracks).toHaveLength(LIST_TRACKS_MAX)
    expect(body?.total).toBe(230)
  })

  const one = [track({ ref: 'sc:1', title: 'Т', artist: '', duration_ms: 1000, cover_url: null })]

  it('свой плейлист шлёт source pl:<id>, альбом и кривой id — нет', () => {
    expect(listShareBody('playlist', 'Мой', one, { playlistId: 'pl_abc-1' })?.source).toBe('pl:pl_abc-1')
    expect(listShareBody('playlist', 'Любимые', one)?.source).toBeUndefined()
    expect(listShareBody('album', 'Альбом', one, { playlistId: 'pl_abc-1' })?.source).toBeUndefined()
    expect(listShareBody('playlist', 'Мой', one, { playlistId: 'pl 1/x' })?.source).toBeUndefined()
  })

  it('source: пустой, длиннее 80 и не строка — не шлём', () => {
    expect(listShareSource('')).toBeNull()
    expect(listShareSource(null)).toBeNull()
    expect(listShareSource('a'.repeat(77))).toBe(`pl:${'a'.repeat(77)}`)
    expect(listShareSource('a'.repeat(78))).toBeNull()
  })

  it('снимок превращается в полные треки приложения', () => {
    const snap = parseSnapshot({ kind: 'playlist', name: 'А', tracks: [{ ref: 'sc:5', title: 'Т', artist: 'Б', cover_url: 'https://i1.sndcdn.com/a.jpg' }] })
    expect(snap && snapshotTracks(snap)).toEqual([
      { ref: 'sc:5', title: 'Т', artist: 'Б', artists: [], album: null, duration_ms: 0, cover_url: 'https://i1.sndcdn.com/a.jpg', url: null, explicit: false, available: true },
    ])
  })
})
