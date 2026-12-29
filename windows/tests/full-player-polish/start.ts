import '../../src/app.css'
import { mount } from 'svelte'
import App from '../../src/App.svelte'
import { sidePane } from '../../src/app/side-pane.svelte'
import { api, type Track } from '../../src/lib/api'
import { clips } from '../../src/lib/clips/session.svelte'
import { homeServer } from '../../src/lib/home-server.svelte'
import { library } from '../../src/lib/library.svelte'
import { offline } from '../../src/lib/offline.svelte'
import { settings } from '../../src/lib/settings.svelte'
import { lyrics } from '../../src/lyrics/lyrics.svelte'
import type { Lyrics } from '../../src/lyrics/core/types'
import { home } from '../../src/pages/home-data.svelte'
import { mixes } from '../../src/pages/mixes.svelte'
import { settingsPanel } from '../../src/pages/settings-section.svelte'
import { wave } from '../../src/player/my-wave.svelte'
import { player } from '../../src/player/player.svelte'
import { tempo } from '../../src/player/tempo.svelte'
import { theme } from '../../src/theme/theme.svelte'

const tracks = ['Синхронный трек', 'Трек без текста'].map((title, i) => ({
  ref: 'sc:' + (i + 1), title, artist: 'Пример длинного имени исполнителя', artists: [],
  duration_ms: 80_000, cover_url: null, available: true,
}) as Track)
const text: Lyrics = {
  source: 'sonar', isSynced: true,
  lines: [0,5,10,20,40,60].map(time => ({time, duration: 2, text: 'Строка '+time, isBackground: false})),
}
const music: Array<string | number> = []
const likes: Array<[string, boolean]> = []
const writes: string[] = []
api.allSettings = async () => ({'appearance.surface': 'classic', 'general.language': 'ru', 'general.restore': 'none'})
api.setSetting = async (key) => { writes.push(key) }
api.lyrics = async (track) => ({lyrics: track.ref === tracks[0].ref ? text : null, revision: 1})
api.lyricsOffset = async () => 0
api.lyricsAnnotations = async () => []
let clipSearches = 0
api.clipSearch = async () => { clipSearches++; return {items: []} }
api.likedRefs = async () => []
api.playlists = async () => []
api.setLike = async (ref, on) => { likes.push([ref, on]) }
home.load = home.loadSimilar = homeServer.load = mixes.load = async () => {}
wave.ensureCovers = () => {}
// Platform media boundary only: assert real Sonar controls choose the correct source without audible playback.
player.pause = () => { music.push('pause'); player.playing = false }
player.play = async () => { music.push('play'); player.playing = true }
player.toggle = () => { if (player.playing) player.pause(); else void player.play() }
player.seek = (ms) => { music.push(ms); player.positionMs = ms }

const ID = 'abcdefghijk'
Object.assign(window, {fixture: {
  api, lyrics, settings, clips, player, library, music, likes, writes,
  // После обновления Vite импорт из браузера без ?t может вернуть второй экземпляр состояния.
  offline, settingsPanel, theme, wave,
  setup(mode: 'dark' | 'light') {
    settings.set('appearance.mode', mode)
    settings.set('appearance.preset', 'neutral')
    settings.set('appearance.surface', 'classic')
    settings.set('appearance.cover_theme', false)
    settings.set('player.visualizer_full', false)
    player.tracks = tracks
    player.order = [0,1]
    player.pos = 0
    player.positionMs = 6_000
    player.playing = false
    if (player.media) Object.defineProperty(player.media, 'paused', {get: () => !player.playing})
    lyrics.view = 'both'
    library.liked = new Set()
    tempo.reverbOn = true
    sidePane.toggle('queue')
  },
  get clipSearches() { return clipSearches },
  clip() { return clips.ctl.playManual(player.current!.ref, ID) },
  visibility(hidden: boolean) {
    if (hidden) Object.defineProperty(document, 'visibilityState', {configurable: true, value: 'hidden'})
    else Reflect.deleteProperty(document, 'visibilityState')
    document.dispatchEvent(new Event('visibilitychange'))
  },
  stale() { lyrics.ref = tracks[0].ref; lyrics.data = text; lyrics.status = 'ready' },
  absent() { lyrics.ref = tracks[1].ref; lyrics.data = null; lyrics.status = 'none' },
}})
mount(App, {target: document.querySelector('#app')!})
