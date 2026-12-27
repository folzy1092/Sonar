import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

// «база Sonar»: настройки переживают перезапуск (новый экземпляр NewReleases), в отличие от памяти объекта
const h = vi.hoisted(() => ({ store: {} as Record<string, unknown>, feed: [] as unknown[], toasts: [] as string[], failed: false }))
vi.mock('./api', () => ({ api: { releaseFeed: async () => h.feed } }))
vi.mock('./taste-auto.svelte', () => ({ tasteAuto: { releaseFilter: async () => null } }))
vi.mock('./settings.svelte', () => ({
  settings: {
    primaryLibrary: true,
    load: async () => {},
    get loadFailed() {
      return h.failed
    },
    get: (k: string) => h.store[k] ?? (k === 'notify.releases' ? true : []),
    set: (k: string, v: unknown) => void (h.store[k] = v),
  },
}))
vi.mock('./toast.svelte', () => ({ toast: { show: (text: string) => void h.toasts.push(text) } }))
vi.mock('./i18n.svelte', () => ({ t: (s: string) => s }))
vi.mock('../app/router.svelte', () => ({ openRef: () => {} }))
vi.mock('../player/player.svelte', () => ({ player: {} }))

import { AFTER_PAGE_GAP, isFresh, NewReleases, remember, toastPick, unseenFresh } from './new-releases.svelte'
import type { ReleaseItem } from './api'
import { groupReleases } from './release-groups'

const NOW = Date.parse('2026-11-22T12:00:00')
const item = (ref: string, released: string): ReleaseItem => ({ ref, kind: 'album', title: ref, artist: 'ШИПЫ', cover_url: null, released, track: null })

describe('новинки исполнителей', () => {
  it('свежее — за последнюю неделю, не из будущего', () => {
    expect(isFresh('2026-11-22', NOW)).toBe(true)
    expect(isFresh('2026-11-16', NOW)).toBe(true)
    expect(isFresh('2026-11-14', NOW)).toBe(false)
    expect(isFresh('2026-11-30', NOW)).toBe(false)
    expect(isFresh('мусор', NOW)).toBe(false)
  })

  it('в колокольчик — только свежее и ещё не виденное, порядок ленты сохраняется', () => {
    const feed = [item('a', '2026-11-21'), item('b', '2026-11-20'), item('c', '2026-11-01')]
    expect(unseenFresh(feed, new Set(['a']), NOW).map((i) => i.ref)).toEqual(['b'])
    expect(unseenFresh(feed, new Set(), NOW).map((i) => i.ref)).toEqual(['a', 'b'])
  })

  it('тост — один раз на релиз, даже если колокольчик не открывали', () => {
    const unseen = [item('a', '2026-11-21'), item('b', '2026-11-20')]
    expect(toastPick(unseen, new Set())?.ref).toBe('a')
    expect(toastPick(unseen, new Set(['a']))).toBeUndefined()
    expect(toastPick([], new Set())).toBeUndefined()
  })

  it('память: без повторов, мусор отбрасывается, выпадают самые старые', () => {
    expect(remember(['a', 'b'], ['b', 'c'])).toEqual(['a', 'b', 'c'])
    expect(remember(['a', 1, null, 'b'], 'мусор')).toEqual(['a', 'b'])
    expect(remember(undefined, ['a'])).toEqual(['a'])
    expect(remember(['a', 'b', 'c'], ['d'], 3)).toEqual(['b', 'c', 'd'])
  })
})

describe('новинки между запусками', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    vi.setSystemTime(NOW)
    h.store = {}
    h.toasts = []
    h.failed = false
    h.feed = [item('a', '2026-11-21'), item('b', '2026-11-20')]
  })
  it('K03 · просмотр одного альбома не скрывает остальные релизы, фильтры совместимы', async () => {
    const song = { ...item('sc:9', '2026-11-19'), kind:'track', track:{ref:'sc:9',album:null} }
    h.feed.push(song, song)
    const r = new NewReleases()
    await r.check()
    expect(r.unread).toBe(3)
    expect(r.feed(true,true).map(g=>g.ref)).toEqual(['sc:9'])
    r.markOne(r.fresh[0])
    expect(r.unread).toBe(2)
    const again = new NewReleases()
    await again.check()
    expect(again.feed(true,false).map(g=>g.ref)).toEqual(['b','sc:9'])
    again.markOne(again.fresh[2])
    expect(again.feed(true,true)).toEqual([])
    expect(again.feed(false,true)).toHaveLength(1)
    expect(again.unread).toBe(1)
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('после «Обновить» у исполнителя — не чаще раза в 5 минут', () => {
    const r = new NewReleases()
    expect(r.checkAfterPage(NOW)).toBe(true)
    expect(r.checkAfterPage(NOW + 60_000)).toBe(false)
    expect(r.checkAfterPage(NOW + AFTER_PAGE_GAP)).toBe(true)
  })

  it('тост о релизе — один раз, и после перезапуска тоже', async () => {
    const first = new NewReleases()
    await first.check()
    expect(h.toasts).toHaveLength(1)
    expect(first.unread).toBe(2)
    await first.check()
    const again = new NewReleases() // перезапуск Sonar
    await again.check()
    expect(h.toasts).toHaveLength(1)
    expect(again.unread).toBe(2) // колокольчик не открывали — число остаётся
  })

  it('открыл колокольчик — после перезапуска ничего «нового», новый релиз — один тост', async () => {
    const first = new NewReleases()
    await first.check()
    first.markSeen()
    expect(first.unread).toBe(0)
    expect([...first.marked]).toEqual(['a', 'b']) // точка у тех, что были новыми
    first.markSeen()
    expect(first.marked.size).toBe(0) // второй раз открыл — уже не новые

    const again = new NewReleases()
    await again.check()
    expect(again.unread).toBe(0)
    expect(h.toasts).toHaveLength(1)

    h.feed = [item('c', '2026-11-22'), ...(h.feed as ReleaseItem[])]
    await again.check()
    expect(again.unread).toBe(1)
    expect(h.toasts).toHaveLength(2)
    await new NewReleases().check()
    expect(h.toasts).toHaveLength(2)
  })

  it('увидел в колокольчике до тоста — тоста о нём уже не будет', async () => {
    h.store['notify.releases_toasted'] = ['a', 'b']
    const r = new NewReleases()
    await r.check()
    h.feed = [item('c', '2026-11-22'), ...(h.feed as ReleaseItem[])]
    h.store['notify.releases'] = false // тосты выключены, пока «c» появился
    r.fresh = groupReleases(h.feed as ReleaseItem[])
    r.markSeen()
    h.store['notify.releases'] = true
    await new NewReleases().check()
    expect(h.toasts).toHaveLength(0)
  })

  it('тост — только о той записи, о которой он был: остальные непросмотренные не «уведомлены»', async () => {
    await new NewReleases().check()
    expect(h.toasts).toHaveLength(1)
    const toasted = h.store['notify.releases_toasted'] as string[]
    expect(toasted).toEqual(expect.arrayContaining(['album:a', 'a']))
    expect(toasted).not.toContain('album:b')
    expect(toasted).not.toContain('b')
  })

  it('синк принёс память между проверками — о том же тоста нет, а записанное содержит пришедшее', async () => {
    const r = new NewReleases()
    await r.check() // тост об «a»; память прочитана при запуске
    expect(h.toasts).toHaveLength(1)
    // другое устройство уже сказало об «c» и увидело «b»; синк слил это в базу
    h.store['notify.releases_toasted'] = [...(h.store['notify.releases_toasted'] as string[]), 'album:c', 'c', 'sync-toasted']
    h.store['notify.releases_seen'] = ['album:b', 'b', 'sync-seen']
    h.feed = [item('c', '2026-11-22'), ...(h.feed as ReleaseItem[])]
    await r.check()
    expect(h.toasts, 'об «c» уже говорили на другом устройстве').toHaveLength(1)
    expect(r.unread).toBe(2) // «a» и «c»: «b» увидели там
    // новая запись «d»: тост есть, и приехавшие ключи не потеряны
    h.feed = [item('d', '2026-11-22'), ...(h.feed as ReleaseItem[])]
    await r.check()
    expect(h.toasts).toHaveLength(2)
    expect(h.store['notify.releases_toasted']).toEqual(expect.arrayContaining(['album:c', 'sync-toasted', 'album:d']))
  })

  it('колокольчик открыли после синка — в базу уходит объединение, а не копия с запуска', async () => {
    const r = new NewReleases()
    await r.check()
    h.store['notify.releases_seen'] = ['sync-seen']
    h.store['notify.releases_toasted'] = ['sync-toasted']
    r.markSeen()
    expect(h.store['notify.releases_seen']).toEqual(expect.arrayContaining(['sync-seen', 'album:a', 'a', 'album:b', 'b']))
    expect(h.store['notify.releases_toasted']).toEqual(expect.arrayContaining(['sync-toasted', 'album:a', 'album:b']))
  })

  it('две проверки разом — один тост', async () => {
    const r = new NewReleases()
    await Promise.all([r.check(), r.check()])
    expect(h.toasts).toHaveLength(1)
  })

  it('настройки не прочитались — молчим и память не трогаем', async () => {
    h.failed = true
    const r = new NewReleases()
    await r.check()
    r.fresh = groupReleases(h.feed as ReleaseItem[])
    r.markSeen()
    expect(h.toasts).toHaveLength(0)
    expect(h.store).toEqual({})
  })

  it('новая медиатека не наследует отметки первичного профиля из WebView', async () => {
    vi.stubGlobal('localStorage', { getItem: () => '["a","b"]' })
    const { settings } = await import('./settings.svelte')
    settings.primaryLibrary = false
    try {
      const r = new NewReleases()
      await r.check()
      expect(r.unread).toBe(2)
      expect(h.toasts).toHaveLength(1)
    } finally {
      settings.primaryLibrary = true
    }
  })

  it('память из прежнего localStorage переезжает в базу', async () => {
    vi.stubGlobal('localStorage', {
      getItem: (k: string) => (k === 'sonar.releases.seen' ? '["a"]' : k === 'sonar.releases.toasted' ? '["a","b"]' : null),
    })
    const r = new NewReleases()
    await r.check()
    expect(r.unread).toBe(1)
    expect(h.toasts).toHaveLength(0)
    r.markSeen()
    expect(h.store['notify.releases_seen']).toEqual(expect.arrayContaining(['a', 'b']))
  })
})
