import { describe, expect, it, vi } from 'vitest'
import { invoke } from '@tauri-apps/api/core'
import { api } from './api'

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
vi.mock('./tauri', () => ({ isTauri: true }))
vi.mock('./settings.svelte', () => ({ settings: {} }))
vi.mock('./i18n.svelte', () => ({ t: (key: string) => key }))

const reply = (value: unknown) => vi.mocked(invoke).mockResolvedValueOnce(value)

describe('Страница исполнителя с пересекающимися релизами', () => {
  it.each(['sp', 'yt'])('один ref на строку в дискографии %s, порядок и данные первого вхождения сохраняются', async service => {
    const first = { ref: service + ':a', plays: 19 }
    const other = { ref: service + ':b', plays: 9 }
    reply([first, other, { ...first, plays: null }, other])
    expect(await api.artistTracks(service + 'a:1')).toEqual([first, other])
  })

  it('сеть, повторное открытие из кэша и репосты дают по одному вхождению', async () => {
    const artist = { ref: 'sca:1' }
    const song = { ref: 'sc:1' }
    const album = { ref: 'scalb:1' }
    const page = { artist, top: [song, song], albums: [album, album] }
    for (const read of [api.artistPage, api.artistPageSaved]) {
      reply(page)
      expect(await read(artist.ref)).toEqual({ artist, top: [song], albums: [album] })
    }
    reply(null)
    expect(await api.artistPageSaved(artist.ref)).toBeNull()
    reply(page.top)
    expect(await api.artistReposts(artist.ref)).toEqual([song])
    expect(page.top).toHaveLength(2)
  })

  it('категории поиска уникальны независимо друг от друга, позиции трека в альбоме сохраняются', async () => {
    const artist = { ref: 'yma:7' }, album = { ref: 'ymalb:7' }
    const playlist = { ref: 'ympl:7' }, track = { ref: 'ym:7' }
    reply({ artists: [artist, artist], albums: [album, album], playlists: [playlist, playlist] })
    expect(await api.searchMore('тест', 'ym')).toEqual({ artists: [artist], albums: [album], playlists: [playlist] })
    reply({ album, tracks: [track, track] })
    expect((await api.albumPage(album.ref)).tracks).toEqual([track, track])
  })
})
