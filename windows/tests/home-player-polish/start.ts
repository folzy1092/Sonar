import '../../src/app.css'
import { mount } from 'svelte'
import Home from '../../src/pages/Home.svelte'
import MiniPlayer from '../../src/app/MiniPlayer.svelte'
import { home } from '../../src/pages/home-data.svelte'
import { homeServer } from '../../src/lib/home-server.svelte'
import { mixes } from '../../src/pages/mixes.svelte'
import { api, type Track } from '../../src/lib/api'
import { downloads } from '../../src/lib/downloads.svelte'
import { hotkeys } from '../../src/lib/hotkeys.svelte'
import { library } from '../../src/lib/library.svelte'
import { settings } from '../../src/lib/settings.svelte'
import { wave } from '../../src/player/my-wave.svelte'
import { player } from '../../src/player/player.svelte'
import { eq } from '../../src/player/eq.svelte'
import { tempo } from '../../src/player/tempo.svelte'
import { theme } from '../../src/theme/theme.svelte'

const track = {
  ref: 'sc:100', title: 'Очень длинное название трека '.repeat(14), artist: 'Север',
  artists: [], duration_ms: 98000, available: true, cover_url: null,
} as Track
player.tracks = [track]
player.order = [0]
player.pos = 0
home.load = home.loadSimilar = homeServer.load = mixes.load = async () => {}
wave.prefetch = async () => {}
wave.ensureCovers = () => {}
downloads.fillLiked = async () => {}
api.setSetting = async () => {}
const likeCalls: [string, boolean][] = []
api.setLike = async (ref, on) => { likeCalls.push([ref, on]) }
window.addEventListener('keydown', (event) => hotkeys.handleSpace(event), true)
window.addEventListener('keydown', (event) => hotkeys.handleKey(event))
window.addEventListener('keyup', (event) => hotkeys.handleKeyUp(event))

Object.assign(window, {
  likeCalls,
  polish(mode: 'dark' | 'light', preset: string, zoom: number, fs = 16, lang: 'ru' | 'de' = 'ru') {
    settings.set('general.language', lang)
    settings.set('appearance.mode', mode)
    settings.set('appearance.surface', 'classic')
    settings.set('appearance.cover_theme', false)
    settings.set('appearance.glass', false)
    settings.set('appearance.preset', preset)
    settings.set('appearance.font_size', fs)
    settings.set('appearance.animations', false)
    settings.set('wave.mode', 'own')
    settings.set('wave.discovery', 'medium')
    settings.set('wave.track_language', 'any')
    settings.set('wave.genre', 'any')
    settings.set('audio.blend_type', 'auto')
    library.liked = new Set()
    eq.enabled = true
    tempo.setRate(1)
    document.documentElement.style.zoom = String(zoom)
  },
})
theme.init()
const root = document.querySelector<HTMLElement>('#home')!
root.style.cssText = 'height:calc(100% - var(--player-h)); padding:12px 48px; overflow:auto;'
mount(Home, { target: root })
mount(MiniPlayer, { target: document.querySelector('#player')! })
