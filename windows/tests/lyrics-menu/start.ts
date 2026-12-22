import '../../src/app.css'
import { mount } from 'svelte'
import { player } from '../../src/player/player.svelte'
import FullPlayer from '../../src/player/FullPlayer.svelte'
import { api, type Track } from '../../src/lib/api'
import { lyrics } from '../../src/lyrics/lyrics.svelte'
import { lyricPick } from '../../src/lyrics/lyric-pick.svelte'
import { settings } from '../../src/lib/settings.svelte'
import { hotkeys } from '../../src/lib/hotkeys.svelte'
import { theme } from '../../src/theme/theme.svelte'

const track = { ref: 'sc:42', title: 'After the rain', artist: 'Example artist', artists: [], duration_ms: 80_000, cover_url: null } as Track
player.tracks = [track]
player.order = [0]
player.pos = 0
lyrics.ref = track.ref
lyrics.status = 'ready'
lyrics.data = { source: 'sonar', isSynced: true, lines: [
  { text: 'Свет в окнах погаснет под утро', time: 0, duration: 2, isBackground: false, words: [{ text: 'Свет', time: 0, duration: 0.25, isBackground: false, hasSpaceAfter: true }] },
  { text: 'И станет слышно как идет дождь', time: 2, duration: 3, isBackground: false },
] }
lyrics.line = 0
lyrics.transliteration = ['Svet v oknakh pogasnet pod utro', null]
lyrics.fullscreen = true

const calls: Record<string, unknown> = { playToggle: 0 }
// Те же обработчики на window, что у App.svelte; меняется лишь команда плеера, чтобы не запускать звук.
player.toggle = () => { calls.playToggle = Number(calls.playToggle) + 1 }
window.addEventListener('keydown', (e) => hotkeys.handleSpace(e), true)
window.addEventListener('keydown', (e) => hotkeys.handleKey(e))
window.addEventListener('keyup', (e) => hotkeys.handleKeyUp(e))
api.setLike = async (_ref, on) => { calls.likes = Number(calls.likes ?? 0) + 1; calls.liked = on }
api.setSetting = async (key, value) => { calls[key] = value }
api.setLyricsOffset = async (ref, ms) => { calls[ref] = ms }
api.openUrl = async (url) => { calls.opened = url }
api.allSettings = async () => ({})
api.lyrics = async (_track, refresh) => {
  calls.refresh = refresh
  return { lyrics: lyrics.data, revision: 1, refresh_outcome: 'current' }
}
api.lyricsAnnotations = async () => []
api.lyricsTranslate = async (lines) => ({ lines: lines.map((_, i) => `Translation ${i + 1}`), source: 'en' })
theme.init()
Object.assign(window, { fixture: { lyrics, lyricPick, player, calls, settings } })
mount(FullPlayer, { target: document.querySelector('#fixture')! })

// Управляем ответами IPC, оставляя реальные смену трека, кеш, повтор и экран.
if (location.search === '?lookup') {
  const pending: Array<(value: string) => void> = []
  api.lyricsOffset = async () => 0
  api.lyrics = (song, refresh) => new Promise((resolve, reject) => {
    calls.refresh = refresh
    pending.push(value => {
      if (value === 'failed') return reject(new Error('offline'))
      const empty = value === 'missing' || value === 'error'
      resolve({
        lyrics: empty ? null : { source: 'sonar', isSynced: false, lines: [
          { text: value === 'blank' ? '   ' : value, time: 0, duration: 3, isBackground: false },
        ] },
        revision: 2,
        refresh_outcome: value === 'error' ? 'error' : empty || value === 'blank' ? 'missing' : 'found',
      })
    })
    calls.track = song.ref
  })
  const select = (ref: string) => { player.tracks = [{ ...track, ref, title: ref }] }
  Object.assign(window, { lookupTest: { select, pending } })
  select('sc:100')
  lyrics.init()
}
