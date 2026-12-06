// Профиль друга: всё, что видно, нажимается (FIXES Э5в §1, NOT_AI №28). Компонентов в тестах не монтируем —
// сторож по исходнику: строки Любимых — общий `TrackRow` с `onplay`, который зовёт плеер; кнопки «для гостей» нет.
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'
import { publicTrack } from '../../lib/public-profile'

const src = readFileSync(fileURLToPath(new URL('./ProfileView.svelte', import.meta.url)), 'utf8')

describe('профиль друга', () => {
  it('строка Любимых — общая строка трека, клик зовёт плеер', () => {
    expect(src).toMatch(/<TrackRow \{track\} onplay=\{\(\) => playLiked\(i\)\} \/>/)
    expect(src).toMatch(/const playLiked = \(i: number\) => player\.playList\(liked, i,/)
  })

  it('плейлист, исполнитель и «и ещё N» нажимаются', () => {
    expect(src).toContain('onclick={() => openPlaylist(pl.id)}')
    // исполнитель: со ссылкой — его страница, без неё — поиск по имени
    expect(src).toContain('onclick={() => (ref ? openRef(ref) : findArtist(artist.name))}')
    expect(src).toContain('onclick={loadMore}')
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
