import { describe, expect, it, vi } from 'vitest'
import { daypart, releaseLabel, weekReleases, home, releaseDays } from './home-data.svelte'
import { api, type Album } from '../lib/api'

const album = (ref: string, released: string | null): Album =>
  ({ ref, title: ref, artist: 'A', artists: [], cover_url: null, year: 2026, released, track_count: 1, url: null }) as Album

describe('главная', () => {
  it('часть суток', () => {
    expect([4, 5, 11, 12, 17, 18, 22, 23].map(daypart)).toEqual(['night', 'morning', 'morning', 'day', 'day', 'evening', 'evening', 'night'])
  })
  it('релизы недели — последние 7 дней, без будущих и без даты', () => {
    const now = Date.parse('2026-11-15T12:00:00')
    const list = [album('a', '2026-11-15'), album('b', '2026-11-09'), album('c', '2026-11-08'), album('d', null), album('e', '2026-11-20')]
    expect(weekReleases(list, now).map((a) => a.ref)).toEqual(['a', 'b'])
  })
  it('подпись даты выхода', () => {
    const now = new Date(2026, 10, 15, 12)
    expect(releaseLabel('2026-11-15', now)).toBe('сегодня')
    expect(releaseLabel('2026-11-14', now)).toBe('вчера')
    expect(releaseLabel('2026-11-12', now)).toBe('12 ноя')
    expect(releaseLabel('2025-01-03', now)).toBe('3 янв 2025')
    expect(releaseLabel(null, now)).toBeUndefined()
  })
})

it('21 декабря — ровно семь календарных дат, валидные релизы по убыванию, без копии GTA 666', () => {
  const now = new Date(2026, 11, 21, 23, 59, 59).getTime()
  const gta = { ...album('ymalb:1', '2026-12-20'), title: 'GTA 666 GOLDEN EDITION' }
  const archive = ['2033-11-27', '2032-12-30', '2025-03-30', '2026-12-14', '2026-12-22', '2026', null, ''].map((d, i) => album(String(i), d))
  expect(weekReleases(archive, now)).toEqual([])
  const list = [...archive, album('scalb:2', '2026-12-15'), gta, { ...gta, released: '2026-12-19' },
    { ...gta, ref: 'ymalb:2', track_count: 12 }, album('ymalb:3', '2026-12-21')]
  expect(weekReleases(list, now).map(a => a.ref)).toEqual(['ymalb:3', 'ymalb:1', 'ymalb:2', 'scalb:2'])
  expect(weekReleases(list, now + 1000).some(a => a.ref === 'scalb:2')).toBe(false)
  expect(weekReleases([album('bad', '2026-02-30')], new Date(2026, 2, 3).getTime())).toEqual([])
  expect(releaseLabel('2026-02-30')).toBeUndefined()
})

it('пустая неделя, кэш на границе суток и сбой загрузки завершают ожидание', async () => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date(2026, 11, 21, 23, 59))
  const get = vi.spyOn(api, 'homeReleases').mockResolvedValueOnce([album('ymalb:9', '2026-12-15')])
    .mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce([])
  try {
    await home.loadReleases()
    await home.loadReleases()
    expect(get).toHaveBeenCalledTimes(1)
    expect(get).toHaveBeenCalledWith(releaseDays())
    expect(weekReleases(home.releases)).toHaveLength(1)
    vi.setSystemTime(new Date(2026, 11, 22))
    await home.loadReleases()
    expect(get).toHaveBeenCalledTimes(2)
    expect(weekReleases(home.releases)).toEqual([])
    expect(home.releasesLoading).toBe(false)
    await home.loadReleases()
    expect(home.releases).toEqual([])
    expect(home.releasesLoading).toBe(false)
  } finally {
    get.mockRestore()
    vi.useRealTimers()
  }
})
