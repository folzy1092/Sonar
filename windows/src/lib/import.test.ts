import { describe, expect, it } from 'vitest'
import type { Track } from './api'
import {
  EMPTY_IMPORT,
  applyProgress,
  fromResult,
  importSummary,
  importTracks,
  isCollectionLink,
  manualQuery,
  newJobId,
  progressShare,
  unreadCount,
  type ImportHead,
  type ImportState,
} from './import'

function track(ref: string, over: Partial<Track> = {}): Track {
  return {
    ref,
    title: `Song ${ref}`,
    artist: 'Artist',
    artists: [],
    album: null,
    duration_ms: 1000,
    cover_url: null,
    url: null,
    explicit: false,
    available: true,
    ...over,
  }
}

const head: ImportHead = {
  service: 'am',
  album: false,
  title: 'Hits',
  owner: 'Apple Music',
  cover_url: null,
  total: 5,
  source: 'https://music.apple.com/us/playlist/hits/pl.1',
}

const source = [track('am:1'), track('am:2'), track('am:3')]

function started(): ImportState {
  return applyProgress(EMPTY_IMPORT, { kind: 'head', job: 'j', head, tracks: source })
}

describe('applyProgress', () => {
  it('шапка задаёт треки, все ещё ищутся', () => {
    const s = started()
    expect(s.head).toEqual(head)
    expect(s.steps).toEqual([null, null, null])
    expect(importSummary(s)).toEqual({ checked: 0, matched: 0, total: 3, missing: [], done: false })
  })

  it('шаги приходят в любом порядке, прежнее состояние не меняется', () => {
    const a = started()
    const b = applyProgress(a, { kind: 'step', job: 'j', step: { index: 2, status: 'missing', track: null } })
    const c = applyProgress(b, { kind: 'step', job: 'j', step: { index: 0, status: 'found', track: track('ym:10') } })
    expect(a.steps).toEqual([null, null, null])
    expect(b.steps[2]?.status).toBe('missing')
    expect(importSummary(c)).toEqual({ checked: 2, matched: 1, total: 3, missing: [2], done: false })
  })

  it('шаг с чужим номером не ломает состояние', () => {
    const s = started()
    expect(applyProgress(s, { kind: 'step', job: 'j', step: { index: 9, status: 'kept', track: track('sc:1') } })).toBe(s)
  })
})

describe('итог', () => {
  const result = {
    head,
    tracks: source,
    steps: [
      { index: 0, status: 'found' as const, track: track('ym:10') },
      { index: 1, status: 'kept' as const, track: track('sc:5') },
      { index: 2, status: 'found' as const, track: track('ym:10') },
    ],
  }

  it('fromResult — всё проверено, «нашлось 3 из 3»', () => {
    const s = fromResult(result)
    expect(importSummary(s)).toEqual({ checked: 3, matched: 3, total: 3, missing: [], done: true })
    expect(progressShare(importSummary(s))).toBe(1)
  })

  it('треки плейлиста — по порядку источника, без повторов', () => {
    expect(importTracks(fromResult(result)).map((t) => t.ref)).toEqual(['ym:10', 'sc:5'])
  })

  it('ненайденные в плейлист не попадают', () => {
    const s = applyProgress(started(), { kind: 'step', job: 'j', step: { index: 1, status: 'missing', track: null } })
    expect(importTracks(s)).toEqual([])
  })

  it('Apple отдала не все треки — сколько не прочиталось', () => {
    expect(unreadCount(started())).toBe(2)
    expect(unreadCount(EMPTY_IMPORT)).toBe(0)
  })
})

describe('isCollectionLink', () => {
  const id = '37i9dQZF1DXcBWIGoYBM5M'
  it('плейлисты и альбомы — на экран переноса', () => {
    for (const link of [
      `https://open.spotify.com/playlist/${id}?si=abc`,
      `open.spotify.com/intl-de/album/${id}`,
      `spotify:playlist:${id}`,
      `spotify:album:${id}`,
      'https://open.spotify.com/collection/tracks',
      'https://music.yandex.ru/album/123',
      'https://music.yandex.ru/users/folzy/playlists/1003',
      'https://music.youtube.com/playlist?list=PLabc_123',
      'https://music.youtube.com/browse/MPREb_abc',
      'https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLabc_123',
      'https://soundcloud.com/folzy/sets/night-drive',
      'https://music.apple.com/ru/album/housewife/6822497770',
      'https://music.apple.com/us/playlist/todays-hits/pl.f4d106fed2bd41149aaacabb233eb5eb?l=ru',
    ]) {
      expect(isCollectionLink(link), link).toBe(true)
    }
  })

  it('трек, артист и неясное — в Поиск', () => {
    for (const link of [
      `https://open.spotify.com/track/${id}`,
      `https://open.spotify.com/intl-de/track/${id}`,
      `spotify:track:${id}`,
      `https://open.spotify.com/artist/${id}`,
      'https://music.yandex.ru/album/123/track/456',
      'https://music.yandex.ru/track/456',
      'https://music.yandex.ru/artist/789',
      'https://youtu.be/dQw4w9WgXcQ',
      'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      'https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=RDdQw4w9WgXcQ',
      'https://music.apple.com/us/artist/tate-mcrae/1446365464',
      'https://music.apple.com/library/playlist/p.abc',
      'https://music.apple.com/us/album/housewife',
      'https://soundcloud.com/folzy/night-drive',
      'https://soundcloud.com/folzy',
      'https://soundcloud.com/folzy/sets',
      'https://on.soundcloud.com/abc123',
      '',
    ]) {
      expect(isCollectionLink(link), link).toBe(false)
    }
  })
})

describe('помощники', () => {
  it('запрос «Искать вручную» — исполнитель и название', () => {
    expect(manualQuery({ artist: ' Tate  McRae', title: 'Housewife ' })).toBe('Tate McRae Housewife')
  })

  it('доля прогресса', () => {
    expect(progressShare({ checked: 1, matched: 1, total: 4, missing: [], done: false })).toBe(0.25)
    expect(progressShare({ checked: 0, matched: 0, total: 0, missing: [], done: false })).toBe(0)
  })

  it('id задач не повторяются', () => {
    expect(newJobId(1)).not.toBe(newJobId(1))
  })
})
