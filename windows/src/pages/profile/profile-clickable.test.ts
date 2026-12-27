// Профиль друга: всё, что видно, нажимается (FIXES Э5в §1, NOT_AI №28). Компонентов в тестах не монтируем —
// сторож по исходнику: строки Любимых — общий `TrackRow` с `onplay`, который зовёт плеер; кнопки «для гостей» нет.
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'
import { publicTrack, verifiedServerArtist } from '../../lib/public-profile'
import { fromServerProfile } from '../../lib/friends-core'
import { profileArtistTarget } from './artist-card'

const src = readFileSync(fileURLToPath(new URL('./ProfileView.svelte', import.meta.url)), 'utf8')

describe('профиль друга', () => {
  it('строка Любимых — общая строка трека, клик зовёт плеер', () => {
    expect(src).toMatch(/<TrackRow \{track\} onplay=\{\(\) => playLiked\(i\)\} \/>/)
    expect(src).toMatch(/const playLiked = \(i: number\) => player\.playList\(liked, i,/)
  })

  it('плейлисты и Любимые друга ведут на страницы списков, в своём профиле «и ещё» дочитывает строки', () => {
    expect(src).toMatch(/router\.go\(['"]shared['"]/)
    expect(src).toMatch(/router\.go\(['"]friend-likes['"],\s*profile\.username\)/)
    expect(src).toMatch(/onclick\s*=\s*\{\s*loadMore\s*\}/)
  })

  it('подтверждённый артист открывается напрямую, если рефа нет — обычный поиск, только онлайн', () => {
    expect(src).toMatch(/<ProfileArtist\b/)
    expect(profileArtistTarget({ name: 'Исполнитель', ref: 'sca:42', ref_verified: true }, true)).toEqual({ page: 'artist', ref: 'sca:42' })
    expect(profileArtistTarget({ name: ' Исполнитель ', ref: 'sc:42' }, false)).toEqual({ page: 'search', name: 'Исполнитель' })
    expect(profileArtistTarget({ name: 'Исполнитель', ref: null }, true)).toBeNull()
  })

  it('старый сервер не может выдать ссылку на загрузчика вместо артиста', () => {
    const legacy = { name: 'Исполнитель', ref: 'sca:42', avatar_url: 'https://old.invalid/owner', cover_url: 'https://old.invalid/cover', plays: 1 }
    const verified = { ...legacy, ref_verified: true }
    expect(fromServerProfile({ top_artists: [legacy, verified] }).top_artists).toEqual([
      { ...legacy, ref: null, avatar_url: null }, verified,
    ])
    expect(profileArtistTarget(verifiedServerArtist(legacy), false)).toEqual({ page: 'search', name: legacy.name })
    expect(profileArtistTarget(verifiedServerArtist(verified), false)).toEqual({ page: 'artist', ref: 'sca:42' })
  })

  it('кнопки «для гостей» в приложении нет', () => {
    expect(src).not.toContain('Кнопка для гостей на сайте')
  })

  it('трек профиля превращается в трек плеера', () => {
    expect(publicTrack({ ref: 'sc:1', title: 'т', artist: 'а', cover_url: null, duration_ms: 1000 })).toEqual({
      ref: 'sc:1',
      title: 'т',
      artist: 'а',
      artists: [],
      album: null,
      duration_ms: 1000,
      cover_url: null,
      url: null,
      explicit: false,
      available: true,
    })
  })
})
