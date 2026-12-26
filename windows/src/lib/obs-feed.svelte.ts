// Плашка OBS: следит за текстом, сдвигом, акцентом и переключателем `obs.lyrics` и отдаёт строки в Rust.
// Запускается один раз из App. Акцент — по обложке текущего трека (`colorOf`), а не тема окна: тема
// меняется с задержкой и может быть закреплена готовым стилем; без обложки — белый.
import { lyrics } from '../lyrics/lyrics.svelte'
import { colorOf } from '../theme/theme.svelte'
import type { RGB } from '../theme/palette'
import { player } from '../player/player.svelte'
import { api } from './api'
import { obsFeed, obsFeedKey } from './obs-feed'
import { settings } from './settings.svelte'
import { privateSession } from './private-session.svelte'

let started = false

export function startObsFeed() {
  if (started) return
  started = true
  let last = ''
  let cover = $state<{ url: string; rgb: RGB | null } | null>(null)
  $effect.root(() => {
    $effect(() => {
      const url = privateSession.active ? '' : player.current?.cover_url ?? ''
      if (!url) {
        cover = null
        return
      }
      let alive = true
      colorOf(url).then(
        (rgb) => {
          if (alive) cover = { url, rgb }
        },
        () => {
          if (alive) cover = { url, rgb: null }
        },
      )
      return () => {
        alive = false
      }
    })
    $effect(() => {
      const url = privateSession.active ? '' : player.current?.cover_url ?? ''
      const feed = obsFeed({
        enabled: !privateSession.active && settings.get('obs.lyrics'),
        currentRef: privateSession.active ? null : player.current?.ref ?? null,
        lyricsRef: lyrics.ref,
        synced: !!lyrics.data?.isSynced,
        lines: lyrics.data?.lines ?? [],
        offsetSec: lyrics.offset,
        // пока цвет новой обложки не посчитан — белый, а не акцент прошлого трека
        accent: url && cover?.url === url ? cover.rgb : null,
      })
      const key = obsFeedKey(feed)
      if (key === last) return
      last = key
      void api.obsFeed(feed).catch(() => {
        last = ''
      })
    })
  })
}
