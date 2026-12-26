// Проверяем сам компонент без источника видео. Правила доступности клипов не изменяются.
import './screens'
import { mount } from 'svelte'
import ClipLines from '../../src/player/ClipLines.svelte'
import { player } from '../../src/player/player.svelte'
import { lyrics } from '../../src/lyrics/lyrics.svelte'

Object.assign(window, {
  showColumn() {
    const trackRef = player.current!.ref
    lyrics.ref = trackRef
    lyrics.status = 'ready'
    lyrics.data = { source: 'sonar', isSynced: true, lines: Array.from({ length: 40 }, (_, i) =>
      ({ time: 3 * i, duration: 3, text: 'Строка ' + (i + 1), isBackground: false })) }
    mount(ClipLines, { target: document.querySelector('#column')!, props: { mode: 'full', trackRef } })
  },
})
