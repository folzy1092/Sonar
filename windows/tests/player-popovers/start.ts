import '../../src/app.css'
import { mount } from 'svelte'
import PinShelf from '../../src/components/PinShelf.svelte'
import BlendButton from '../../src/player/BlendButton.svelte'
import EqButton from '../../src/player/EqButton.svelte'
import { player } from '../../src/player/player.svelte'
import { homeServer } from '../../src/lib/home-server.svelte'
import { settings } from '../../src/lib/settings.svelte'
import { hotkeys } from '../../src/lib/hotkeys.svelte'
import { api, type Track } from '../../src/lib/api'
import type { BlendAnalysis } from '../../src/player/blend/analysis'
import type { DeckChain } from '../../src/player/blend/deck-chain'
import { tempo } from '../../src/player/tempo.svelte'
import { eq } from '../../src/player/eq.svelte'
import { sleep } from '../../src/player/sleep.svelte'
import { theme } from '../../src/theme/theme.svelte'
import { remoteFlags } from '../../src/lib/remote-flags.svelte'
import { account } from '../../src/lib/account.svelte'
import TransitionSettings from '../../src/pages/settings/TransitionSettings.svelte'

api.allSettings = async () => ({})
api.setSetting = async () => {}
homeServer.load = async () => {}
const pins = ['liked', 'wave', ...Array.from({ length: 4 }, (_, i) => `scpl:${i}`)]
let toggles = 0
player.toggle = () => { toggles++ }
window.addEventListener('keydown', (event) => hotkeys.handleSpace(event), true)
window.addEventListener('keydown', (event) => hotkeys.handleKey(event))
window.addEventListener('keyup', (event) => hotkeys.handleKeyUp(event))
theme.init()
mount(PinShelf, { target: document.querySelector('#pins')!, props: { withHandoff: true } })
const sound = document.querySelector<HTMLElement>('#sound')!
sound.style.cssText = 'position:fixed; display:flex; right:12px; bottom:12px; gap:4px;'
mount(TransitionSettings, { target: document.querySelector('#audio-settings')! })
mount(BlendButton, { target: sound })
mount(EqButton, { target: sound })
// Без загрузки и живого звука: настоящие планировщик, действия Player и DOM.
const refs = ['local:fixture-a', 'local:fixture-b']
const files = refs.map((ref, i): Track => ({
  ref, title: i ? 'Летний дождь' : 'Стеклянный берег',
  artist: 'Студия', artists: [], album: null, duration_ms: 122000,
  cover_url: null, url: null, explicit: false, available: true,
}))
const analyses = new Map(refs.map(ref => {
  const values = (v: number) => Array(64).fill(v)
  return [ref, {
    version: 1, ref, durationMs: 122000, startMs: 0, endMs: 120000, bpm: 128,
    bpmConf: .9, beatMs: 468.75, firstBeatMs: 0, downbeat: 0, gridStable: true,
    key: 0, keyConf: .8, loudness: -10, bars: { energy: values(.5), low: values(.5), mid: values(.3), onsets: values(.5) },
    phrases: ['intro', 'body', 'drop', 'outro'].map((kind, i) => ({ bar: i * 16, kind })),
  } as unknown as BlendAnalysis] as const
}))
const media = document.createElement('audio')
Object.defineProperties(media, {
  currentTime: { value: 30, writable: true },
  duration: { value: 122, writable: true },
  paused: { value: false },
  readyState: { value: 4 },
  src: { value: 'fixture' },
})
const deck = { el: media, chain: {} as DeckChain }
function replan() {
  const scope = player.blendPlanScope
  if (!scope) throw Error('fixture has no current pair')
  return player.blend.consider({ a: player.current!, b: player.nextTrackPreview, deckA: deck,
    posMs: media.currentTime * 1000, durMs: player.durationMs, enabled: player.blendOn,
    rateA: tempo.rate, linkedA: tempo.linked, manualScope: scope, manualGeneration: player.intentGeneration,
    manualCurrent: () => player.blendPlanScope === scope && player['audio'] === media ? player.intentGeneration : null,
  })
}
function futurePlan() {
  settings.mirror('audio.blend', true)
  settings.mirror('audio.blend_type', 'auto')
  player.tracks = files
  player.entryIds = [100, 101]
  player.order = [0, 1]
  player.pos = 0
  player.playing = true
  player.positionMs = media.currentTime * 1000
  player.durationMs = 122000
  player['audio'] = media
  player['ctx'] = new AudioContext()
  player['saveState'] = () => {}
  player['updateMedia'] = () => {}
  player['blendHost'].analysis = ref => analyses.get(ref) ?? null
  player['blendHost'].feedback = async () => undefined
  player['blendHost'].feedbackRevision = () => 'fixture'
  player['blendHost'].vocals = () => undefined
  player['blendHost'].sound = async () => ({ rate: 1, pitch: 0, linked: false })
  player.blend.cancel()
  return replan()
}
Object.assign(window, { fixture: {
  settings, homeServer, toggles: () => toggles,
  player, eq, futurePlan, replan, media,
  sleep,
  replaceOccurrence: () => { player.entryIds[1]++ },
  // Реальная АЧХ по офлайн-узлам, без запуска осциллятора/вывода.
  eqCurve: () => {
    eq.set([11.5,-11.5,4,0,2,3,-4,-1,7,8,2,0])
    eq.setEnabled(true)
    const ctx = new OfflineAudioContext(2, 128, 48000)
    eq.connect(ctx, ctx.createGain(), ctx.destination)
  },
  // Поддельные данные стенда; реальные gates/настройки и компоненты те же, что в приложении.
  setBlendUnavailable: (off: boolean) => {
    const until = Date.now() + 60_000
    remoteFlags['apply']({ revision: 1, expires_at: until, off: off ? { blend: until } : {} })
  },
  setBlendLocked: (locked: boolean) => { account.user = locked ? { id: 'test-free', username: 'test-free' } as typeof account.user : null },
  setPins: (count: number) => settings.set('tabs.pins', pins.slice(0, count).map(ref => ({ ref, title: ref, cover: null }))),
} })
