import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { decodeShare } from './share-link'
import { collage, listAppLink, listCode, listFailure, parseList, trackHref, trackShare } from './list-page'

const cover = (n: number) => `https://i1.sndcdn.com/artworks-${n}-t500x500.jpg`
const raw = {
  v: 1,
  kind: 'playlist',
  name: '  Ночь  ',
  total: 340,
  by: 'folzy',
  tracks: [
    { ref: 'sc:247755542', title: 'Star Shopping', artist: 'Lil Peep', duration_ms: 142_400, cover_url: cover(1) },
    { ref: 'ym:1695', title: 'Группа крови', artist: 'Кино' },
    { ref: 'local:abc', title: 'Свой файл', artist: 'я' },
    { ref: 'yt:bad', title: 'Битый id', artist: 'x' },
    { ref: 'sp:4uLU6hMCjMI75M1A2tKUQC', title: '', artist: 'без названия' },
  ],
}

describe('код страницы', () => {
  it('из пути с языком и без', () => {
    expect(listCode('/p/Ab3dE7x')).toBe('Ab3dE7x')
    expect(listCode('/en/p/Ab3dE7x/')).toBe('Ab3dE7x')
  })
  it('чужие пути — null', () => {
    expect(listCode('/p/short')).toBeNull()
    expect(listCode('/t/Ab3dE7x')).toBeNull()
    expect(listCode('/p/Ab3dE7x/extra')).toBeNull()
  })
  it('ссылка в приложение', () => {
    expect(listAppLink('Ab3dE7x')).toBe('sonar://playlist/Ab3dE7x')
  })
})

describe('снимок', () => {
  it('битые треки выкидываются, длина — в секундах', () => {
    const s = parseList(raw)!
    expect(s.name).toBe('Ночь')
    expect(s.tracks.map((t) => `${t.service}:${t.id}`)).toEqual(['sc:247755542', 'ym:1695'])
    expect(s.tracks[0]).toMatchObject({ duration: 142, cover: cover(1) })
    expect(s.total).toBe(340)
    expect(s.by).toBe('folzy')
  })
  it('total меньше пришедшего — по числу треков', () => {
    expect(parseList({ ...raw, total: 1 })!.total).toBe(2)
  })
  it('чужая обложка и плохой ник — прочь', () => {
    const s = parseList({ ...raw, cover: 'https://evil.example/x.jpg', by: '<b>' })!
    expect(s.cover).toBeUndefined()
    expect(s.by).toBeUndefined()
  })
  it('без годных треков, без имени, чужой версии или вида — null', () => {
    expect(parseList({ ...raw, tracks: [raw.tracks[2]] })).toBeNull()
    expect(parseList({ ...raw, name: ' ' })).toBeNull()
    expect(parseList({ ...raw, v: 2 })).toBeNull()
    expect(parseList({ ...raw, kind: 'artist' })).toBeNull()
    expect(parseList('x')).toBeNull()
  })
})

describe('строки', () => {
  it('ссылка на страницу трека разбирается обратно', () => {
    const s = parseList(raw)!
    const href = trackHref(s.tracks[0], 'en', s.by)
    expect(trackHref(s.tracks[0], 'en', s.by, 'Ab3dE7x')).toBe('/en/t/Ab3dE7x/sc:247755542')
    expect(trackHref(s.tracks[0], 'ru', s.by, 'Ab3dE7x')).toBe('/t/Ab3dE7x/sc:247755542')
    expect(href.startsWith('/en/t/#')).toBe(true)
    expect(decodeShare(href.slice(href.indexOf('#')))).toEqual(trackShare(s.tracks[0], 'folzy'))
  })
  it('SoundCloud играет на сайте, Яндекс — нет', () => {
    const s = parseList(raw)!
    expect(trackShare(s.tracks[0]).play).toBeUndefined()
    expect(trackShare(s.tracks[1]).play).toBeUndefined()
  })
})

describe('коллаж', () => {
  const t = (c?: string) => ({ service: 'sc' as const, id: '1', title: 'x', artist: '', ...(c ? { cover: c } : {}) })
  it('своя обложка — она', () => {
    expect(collage({ cover: cover(9), tracks: [t(cover(1))] })).toEqual([cover(9)])
  })
  it('четыре разные — сеткой, повторы не считаются', () => {
    expect(collage({ tracks: [t(cover(1)), t(cover(1)), t(cover(2)), t(cover(3)), t(), t(cover(4))] })).toEqual([cover(1), cover(2), cover(3), cover(4)])
  })
  it('меньше четырёх — первая, нет ни одной — пусто', () => {
    expect(collage({ tracks: [t(cover(1)), t(cover(2))] })).toEqual([cover(1)])
    expect(collage({ tracks: [t()] })).toEqual([])
  })
})

// общий пример с ПК, iPhone и сервером: страница видит те же треки и тот же ник
const fixture = JSON.parse(readFileSync(new URL('./list-share.fixture.json', import.meta.url), 'utf8')) as {
  snapshots: { name: string; raw: unknown; expect: { name: string; by?: string; tracks: { ref: string }[] } | null }[]
}

describe('страница по общему примеру', () => {
  it.each(fixture.snapshots)('снимок: $name', (c) => {
    const got = parseList(c.raw)
    if (!c.expect) return expect(got).toBeNull()
    expect(got && { name: got.name, by: got.by, refs: got.tracks.map((t) => `${t.service}:${t.id}`) }).toEqual({
      name: c.expect.name,
      by: c.expect.by,
      refs: c.expect.tracks.map((t) => t.ref),
    })
  })
})

describe('Ответы на запрос публичной подборки', () => {
  it.each([
    [403, 'share_closed', 'closed'],
    [410, 'share_expired', 'expired'],
    [404, 'share_deleted', 'deleted'],
    [404, 'share_closed', 'missing'],
    [401, 'share_deleted', 'missing'],
    [403, 'share_expired', 'missing'],
    [410, 'not_found', 'missing'],
    [404, 'not_found', 'missing'],
    [500, 'share_deleted', 'retry'],
    [429, 'share_expired', 'retry'],
  ] as const)('различает HTTP %i и %s', (status, code, expected) => {
    expect(listFailure(status, { error: { code } })).toBe(expected)
  })

  it('не принимает текст и произвольные поля за точный ответ', () => {
    for (const data of [null, 'share_deleted', { code: 'share_deleted' }, { error: { message: 'share_deleted' } }]) {
      expect(listFailure(404, data)).toBe('missing')
    }
  })
})
