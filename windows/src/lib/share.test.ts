import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import type { Track } from './api'
import { canShare, shareData, shareLink, shareLinkShort, shortLinkOnly } from './share'
import { decodeShare } from './share-link'

const fixture = JSON.parse(readFileSync(new URL('../../../site/src/lib/share-link.fixture.json', import.meta.url), 'utf8'))

const track = (over: Partial<Track> = {}): Track => ({
  ref: 'sc:247755542',
  title: 'Star Shopping',
  artist: 'Lil Peep',
  artists: [],
  album: null,
  duration_ms: 142_300,
  cover_url: 'https://i1.sndcdn.com/artworks-000-t500x500.jpg',
  url: 'https://soundcloud.com/lil_peep/star-shopping?si=tracker',
  explicit: false,
  available: true,
  ...over,
})

describe('ссылка «Поделиться» на ПК', () => {
  it('общий пример сайта и iPhone: та же ссылка', () => {
    const c = fixture.cases[0]
    const twins = { refs: { yt: 'yt:m8QQR-wQA0I', ym: 'ym:41245581' }, urls: {}, sc_full: true }
    expect(shareLink(track(), twins, c.lang)).toBe(c.url)
  })

  it('SoundCloud-отрывок без YouTube — сайт не играет, но кнопки есть', () => {
    const d = shareData(track(), { refs: {}, urls: {}, sc_full: false })
    expect(d?.play).toBeUndefined()
    expect(d?.sl).toBe('lil_peep/star-shopping')
  })

  it('с Яндекса: путь SoundCloud — из ссылки двойника', () => {
    const d = shareData(track({ ref: 'ym:1695', url: 'https://music.yandex.ru/album/1/track/1695' }), {
      refs: { sc: 'sc:5' },
      urls: { sc: 'https://soundcloud.com/kino/gruppa-krovi' },
      sc_full: true,
    })
    expect(d).toMatchObject({ src: 'ym', ids: { ym: '1695', sc: '5' }, sl: 'kino/gruppa-krovi', play: 'sc' })
  })

  it('без личного: в ссылке нет трекеров и чужих обложек', () => {
    const link = shareLink(track({ cover_url: 'https://evil.example/a.jpg' }), null, 'ru')!
    const d = decodeShare(link.split('#')[1])!
    expect(d.c).toBeUndefined()
    expect(link).not.toContain('si=')
    expect(JSON.stringify(d)).not.toContain('tracker')
  })

  it('локальным файлом не делимся', () => {
    expect(canShare(track({ ref: 'local:abc' }))).toBe(false)
    expect(canShare(track())).toBe(true)
  })

  it('короткая ссылка — код сервера; без кода, с ошибкой или долго — длинная', async () => {
    const c = fixture.cases[0]
    const twins = { refs: { yt: 'yt:m8QQR-wQA0I', ym: 'ym:41245581' }, urls: {}, sc_full: true }
    const short = fixture.short[0]
    let sent: Record<string, unknown> | null = null
    const ok = (body: Record<string, unknown>) => ((sent = body), Promise.resolve(short.code))
    expect(await shareLinkShort(track(), twins, short.lang, ok)).toBe(short.url)
    expect(sent).toMatchObject({ v: 1, t: 'Star Shopping', src: 'sc' })
    expect(sent).not.toHaveProperty('by')
    expect(await shareLinkShort(track(), twins, c.lang, null)).toBe(c.url)
    expect(await shareLinkShort(track(), twins, c.lang, () => Promise.reject(new Error('500')))).toBe(c.url)
    expect(await shareLinkShort(track(), twins, c.lang, () => Promise.resolve('bad'))).toBe(c.url)
    expect(await shareLinkShort(track(), twins, c.lang, () => new Promise(() => {}), 10)).toBe(c.url)
    expect(await shareLinkShort(track({ ref: 'local:abc' }), null, 'ru', ok)).toBeNull()
  })

  it('ссылка на карточке строк — только короткая: сервер молчит — без ссылки', async () => {
    const short = fixture.short[0]
    expect(await shortLinkOnly(track(), short.lang, () => Promise.resolve(short.code))).toBe(short.url)
    expect(await shortLinkOnly(track(), short.lang, null)).toBeNull()
    expect(await shortLinkOnly(track(), short.lang, () => Promise.reject(new Error('500')))).toBeNull()
    expect(await shortLinkOnly(track(), short.lang, () => Promise.resolve('bad'))).toBeNull()
    expect(await shortLinkOnly(track(), short.lang, () => new Promise(() => {}), 10)).toBeNull()
    expect(await shortLinkOnly(track({ ref: 'local:abc' }), 'ru', () => Promise.resolve(short.code))).toBeNull()
  })
})
