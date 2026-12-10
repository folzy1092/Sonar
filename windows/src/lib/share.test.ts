import { readFileSync } from 'node:fs'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { Track } from './api'
import { canShare, clearShareCodes, enrichShare, QUICK_WAIT_MS, quickShareLink, shareData, shareLink, shortLinkOnly } from './share'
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

  it('ссылка на карточке строк — только короткая: сервер молчит — без ссылки', async () => {
    const short = fixture.short[0]
    expect(await shortLinkOnly(track(), short.lang, () => Promise.resolve(short.code))).toBe(short.url)
    expect(await shortLinkOnly(track(), short.lang, null)).toBeNull()
    expect(await shortLinkOnly(track(), short.lang, () => Promise.reject(new Error('500')))).toBeNull()
    expect(await shortLinkOnly(track(), short.lang, () => Promise.resolve('bad'))).toBeNull()
    expect(await shortLinkOnly(track(), short.lang, () => new Promise(() => {}), 10)).toBeNull()
    expect(await shortLinkOnly(track({ ref: 'local:abc' }), 'ru', () => Promise.resolve(short.code))).toBeNull()
  })

  describe('быстрая ссылка для буфера', () => {
    const short = fixture.short[0]
    const nothing = () => new Promise<string>(() => {})
    const A = { userId: 'user-a' }
    afterEach(() => {
      vi.useRealTimers()
      clearShareCodes()
    })

    it('код пришёл: короткая, второй раз — из кэша без запроса', async () => {
      const getCode = vi.fn(() => Promise.resolve(short.code))
      const t = track({ ref: 'sc:111' })
      expect(await quickShareLink(t, short.lang, getCode, A)).toEqual({ url: short.url, short: true })
      expect(await quickShareLink(t, short.lang, getCode, A)).toEqual({ url: short.url, short: true })
      expect(getCode).toHaveBeenCalledTimes(1)
    })

    it('запрос по данным без двойников', async () => {
      let sent: Record<string, unknown> | null = null
      await quickShareLink(track({ ref: 'sc:112' }), 'ru', (b) => ((sent = b), Promise.resolve(short.code)), A)
      expect(sent).toMatchObject({ src: 'sc', ids: { sc: '112' } })
    })

    it('ошибка или битый код: длинная ссылка, short: false', async () => {
      const long = shareLink(track({ ref: 'sc:113' }), null, 'ru')
      expect(await quickShareLink(track({ ref: 'sc:113' }), 'ru', () => Promise.reject(new Error('500')), A)).toEqual({ url: long, short: false })
      expect(await quickShareLink(track({ ref: 'sc:113' }), 'ru', () => Promise.resolve('bad'), A)).toEqual({ url: long, short: false })
    })

    it('не вошёл или офлайн (getCode = null): длинная сразу', async () => {
      const t = track({ ref: 'sc:114' })
      expect(await quickShareLink(t, 'ru', null, A)).toEqual({ url: shareLink(t, null, 'ru'), short: false })
    })

    it('сервер молчит: длинная ссылка не позже QUICK_WAIT_MS', async () => {
      vi.useFakeTimers()
      const t = track({ ref: 'sc:115' })
      const p = quickShareLink(t, 'ru', nothing, A)
      await vi.advanceTimersByTimeAsync(QUICK_WAIT_MS)
      expect(await p).toEqual({ url: shareLink(t, null, 'ru'), short: false })
    })

    it('код пришёл после таймаута: в кэше, повтор — короткая без запроса', async () => {
      vi.useFakeTimers()
      const t = track({ ref: 'sc:116' })
      let answer: (c: string) => void = () => {}
      const getCode = vi.fn(() => new Promise<string>((ok) => (answer = ok)))
      const p = quickShareLink(t, short.lang, getCode, A)
      await vi.advanceTimersByTimeAsync(QUICK_WAIT_MS)
      expect((await p)?.short).toBe(false)
      answer(short.code)
      await Promise.resolve()
      expect(await quickShareLink(t, short.lang, getCode, A)).toEqual({ url: short.url, short: true })
      expect(getCode).toHaveBeenCalledTimes(1)
    })

    it('локальный трек: null', async () => {
      expect(await quickShareLink(track({ ref: 'local:abc' }), 'ru', () => Promise.resolve(short.code), A)).toBeNull()
    })

    it('кэш по аккаунту: код A не отдаётся B', async () => {
      const t = track({ ref: 'sc:130' })
      const getCode = vi.fn(() => Promise.resolve(short.code))
      await quickShareLink(t, short.lang, getCode, { userId: 'user-a' })
      expect(await quickShareLink(t, short.lang, getCode, { userId: 'user-b' })).toEqual({ url: short.url, short: true })
      expect(getCode).toHaveBeenCalledTimes(2)
      await quickShareLink(t, short.lang, getCode, { userId: 'user-b' })
      expect(getCode).toHaveBeenCalledTimes(2)
    })

    it('без входа короткой из кэша нет и в кэш ничего не пишется', async () => {
      const t = track({ ref: 'sc:131' })
      const getCode = vi.fn(() => Promise.resolve(short.code))
      await quickShareLink(t, short.lang, getCode, { userId: 'user-a' })
      expect(await quickShareLink(t, 'ru', null, { userId: null })).toEqual({ url: shareLink(t, null, 'ru'), short: false })
      await quickShareLink(t, short.lang, getCode, { userId: null })
      expect(getCode).toHaveBeenCalledTimes(2)
      expect(await quickShareLink(t, 'ru', null, { userId: null })).toMatchObject({ short: false })
    })

    it('clearShareCodes: после выхода кэш пуст', async () => {
      const t = track({ ref: 'sc:132' })
      const getCode = vi.fn(() => Promise.resolve(short.code))
      await quickShareLink(t, short.lang, getCode, A)
      clearShareCodes()
      await quickShareLink(t, short.lang, getCode, A)
      expect(getCode).toHaveBeenCalledTimes(2)
    })

    it('код пришёл после выхода: в кэш не попадает', async () => {
      vi.useFakeTimers()
      const t = track({ ref: 'sc:133' })
      let current: string | null = 'user-a'
      const who = { userId: 'user-a', currentUserId: () => current }
      let answer: (c: string) => void = () => {}
      const slow = vi.fn(() => new Promise<string>((ok) => (answer = ok)))
      const p = quickShareLink(t, short.lang, slow, who)
      await vi.advanceTimersByTimeAsync(QUICK_WAIT_MS)
      await p
      current = null
      answer(short.code)
      await Promise.resolve()
      const fresh = vi.fn(() => Promise.resolve(short.code))
      await quickShareLink(t, short.lang, fresh, who)
      expect(fresh).toHaveBeenCalledTimes(1)
    })

    describe('сервер недоступен: двойники в длинной ссылке', () => {
      const twins = { refs: { yt: 'yt:m8QQR-wQA0I', ym: 'ym:41245581' }, urls: {}, sc_full: true }

      it('таймаут кода, двойники успели: длинная ссылка с их ids', async () => {
        vi.useFakeTimers()
        const t = track({ ref: 'sc:140' })
        const p = quickShareLink(t, 'ru', nothing, A, () => Promise.resolve(twins))
        await vi.advanceTimersByTimeAsync(QUICK_WAIT_MS)
        const r = await p
        expect(r?.short).toBe(false)
        expect(decodeShare(r!.url.split('#')[1])?.ids).toEqual({ sc: '140', yt: 'm8QQR-wQA0I', ym: '41245581' })
      })

      it('код упал сразу, двойники пришли позже, но в бюджете: тоже в ссылке', async () => {
        vi.useFakeTimers()
        const t = track({ ref: 'sc:141' })
        const late = () => new Promise<typeof twins>((ok) => setTimeout(() => ok(twins), 500))
        const p = quickShareLink(t, 'ru', () => Promise.reject(new Error('500')), A, late)
        await vi.advanceTimersByTimeAsync(500)
        expect(decodeShare((await p)!.url.split('#')[1])?.ids).toMatchObject({ yt: 'm8QQR-wQA0I' })
      })

      it('двойники не успели: бюджет общий (1,5 с, не 3), ссылка без них', async () => {
        vi.useFakeTimers()
        const t = track({ ref: 'sc:142' })
        const p = quickShareLink(t, 'ru', nothing, A, nothing as never)
        await vi.advanceTimersByTimeAsync(QUICK_WAIT_MS)
        expect(await p).toEqual({ url: shareLink(t, null, 'ru'), short: false })
      })

      it('ошибка поиска двойников не роняет ссылку', async () => {
        const t = track({ ref: 'sc:143' })
        expect(await quickShareLink(t, 'ru', null, A, () => Promise.reject(new Error('net')))).toEqual({ url: shareLink(t, null, 'ru'), short: false })
      })

      it('код пришёл вовремя: короткая, не дожидаясь двойников', async () => {
        const t = track({ ref: 'sc:144' })
        const r = await quickShareLink(t, short.lang, () => Promise.resolve(short.code), A, nothing as never)
        expect(r).toEqual({ url: short.url, short: true })
      })
    })
  })

  describe('фоновое обогащение двойниками', () => {
    const twins = { refs: { yt: 'yt:m8QQR-wQA0I', ym: 'ym:41245581' }, urls: {}, sc_full: true }

    it('нашлись двойники: код запрашивается с их ids', async () => {
      let sent: Record<string, any> | null = null
      await enrichShare(track({ ref: 'sc:120' }), () => Promise.resolve(twins), (b) => ((sent = b), Promise.resolve(fixture.short[0].code)), { userId: 'user-a' })
      expect(sent).toMatchObject({ src: 'sc', ids: { sc: '120', yt: 'm8QQR-wQA0I', ym: '41245581' } })
    })

    it('двойников нет или те же: повторного запроса нет', async () => {
      const getCode = vi.fn(() => Promise.resolve(fixture.short[0].code))
      await enrichShare(track({ ref: 'sc:121' }), () => Promise.resolve({ refs: {}, urls: {}, sc_full: false }), getCode, { userId: 'user-a' })
      await enrichShare(track({ ref: 'sc:121' }), () => Promise.resolve(null), getCode, { userId: 'user-a' })
      await enrichShare(track({ ref: 'sc:121' }), () => Promise.resolve({ refs: { sc: 'sc:121' }, urls: {}, sc_full: true }), getCode, { userId: 'user-a' })
      expect(getCode).not.toHaveBeenCalled()
    })

    it('вышли, пока шёл запрос: код в кэш не пишется', async () => {
      const t = track({ ref: 'sc:124' })
      const who = { userId: 'user-a', currentUserId: () => null }
      await enrichShare(t, () => Promise.resolve(twins), () => Promise.resolve(fixture.short[0].code), who)
      const getCode = vi.fn(() => Promise.resolve(fixture.short[0].code))
      await quickShareLink(t, 'ru', getCode, { userId: 'user-a' })
      expect(getCode).toHaveBeenCalledTimes(1)
      clearShareCodes()
    })

    it('ошибки глушатся, локальный трек не трогается', async () => {
      const getTwins = vi.fn(() => Promise.reject(new Error('net')))
      await expect(enrichShare(track({ ref: 'sc:122' }), getTwins, () => Promise.reject(new Error('500')), { userId: 'user-a' })).resolves.toBeUndefined()
      await expect(enrichShare(track({ ref: 'sc:123' }), () => Promise.resolve(twins), () => Promise.reject(new Error('500')), { userId: 'user-a' })).resolves.toBeUndefined()
      await enrichShare(track({ ref: 'local:abc' }), getTwins, () => Promise.resolve('x'), { userId: 'user-a' })
      expect(getTwins).toHaveBeenCalledTimes(1)
    })
  })
})
