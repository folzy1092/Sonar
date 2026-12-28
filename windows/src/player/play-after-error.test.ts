// «Играть» после сбоя потока: сломанный источник остаётся в <audio>, и без новой загрузки кнопка молчит.
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { api, type StreamUrl, type Track } from '../lib/api'
import { player } from './player.svelte'

const track = (ref: string): Track => ({ ref, title: ref, artist: 'A', artists: [], album: null, duration_ms: 60_000,
  cover_url: 'https://example.invalid/art.jpg', url: null, explicit: false, available: true })
const stream = (url: string): StreamUrl => ({ kind: 'file', url, quality: 'test', via: null, source: null })
function deck(src = '') {
  const d = { src, paused: !src, currentTime: 0, playbackRate: 1, defaultPlaybackRate: 1, preservesPitch: true,
    play: vi.fn(async () => { d.paused = false }), pause: vi.fn(() => { d.paused = true }),
    removeAttribute: vi.fn(() => { d.src = '' }), load: vi.fn() }
  return d
}
type Deck = ReturnType<typeof deck>
let a: Deck

beforeEach(() => {
  vi.spyOn(api, 'mediaUpdate').mockResolvedValue(undefined)
  vi.spyOn(api, 'savePlayerState').mockResolvedValue(undefined)
  vi.spyOn(api, 'setSetting').mockResolvedValue(undefined)
  vi.spyOn(api, 'trackSound').mockResolvedValue(null)
  vi.spyOn(api, 'recentKeep').mockResolvedValue(undefined)
  vi.spyOn(api, 'fillTracks').mockResolvedValue({ tracks: [], failed: [] })
  vi.spyOn(api, 'streamFallback').mockRejectedValue(new Error('связь пропала'))
  vi.spyOn(api, 'streamUrl').mockResolvedValue(stream('http://localhost/fresh'))
  a = deck('http://localhost/broken')
  const el = a as unknown as HTMLAudioElement
  player['decks'] = [el, deck() as unknown as HTMLAudioElement]
  player['audio'] = el
  player.tracks = [track('sc:a')]; player.order = [0]; player.pos = 0
  player.playing = true; player.positionMs = 42_000
})
afterEach(() => {
  player['audio'] = null; player['decks'] = []; player.tracks = []; player.order = []; player.pos = 0
  player.playing = false; player.loading = false; player.error = null; player['startedAt'] = 0
  vi.restoreAllMocks()
})

it('«Играть» после обрыва потока берёт новую ссылку и продолжает с того же места', async () => {
  await player['onMediaError']('сбой')
  expect(player.error).not.toBeNull()

  await player.play()

  expect(api.streamUrl).toHaveBeenCalledOnce()
  expect(a.src).toBe('http://localhost/fresh')
  expect(a.currentTime).toBe(42)
  expect(player.error).toBeNull()
})

it('обычная пауза и «Играть» ссылку заново не берут', async () => {
  player.pause()
  await player.play()
  expect(api.streamUrl).not.toHaveBeenCalled()
  expect(a.src).toBe('http://localhost/broken')
  expect(a.play).toHaveBeenCalledOnce()
})
