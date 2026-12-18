// Единый источник управления (docs/WINDOWS_CLIP_LYRICS_UI.md): кнопки транспорта вне FullPlayer, клик по текущей
// строке и кнопка волны зовут `player.command(...)` — иначе пока играет клип, они ставят на паузу / листают музыку,
// а не видео. Компоненты тут не собираются, поэтому проверяем исходники.
import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'

const read = (rel: string) => readFileSync(new URL(`../${rel}`, import.meta.url), 'utf8')
const direct = /\bplayer\.(toggle|next|prev|play|pause)\(/

describe('управление текущим треком идёт через player.command', () => {
  for (const file of ['pages/Player.svelte', 'components/TrackRow.svelte', 'app/SidePane.svelte', 'player/my-wave.svelte.ts']) {
    it(file, () => {
      const src = read(file)
      // my-wave: `player.next()` при удалении трека из волны — не пользовательская команда транспорта
      const lines = src.split('\n').filter((l) => direct.test(l))
      const allowed = file === 'player/my-wave.svelte.ts' ? lines.filter((l) => !/player\.next\(\)/.test(l)) : lines
      expect(allowed).toEqual([])
    })
  }
  it('FullPlayer: «Вперёд» не обходит режим клипа', () => {
    expect(read('player/FullPlayer.svelte')).not.toMatch(/\bplayer\.next\(\)/)
  })
})
