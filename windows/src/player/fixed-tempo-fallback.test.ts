import { afterEach, expect, it, vi } from 'vitest'
import { api, type Track } from '../lib/api'
import { settings } from '../lib/settings.svelte'
import { privateSession } from '../lib/private-session.svelte'
import { player } from './player.svelte'
import { tempo } from './tempo.svelte'
import type { BlendAnalysis } from './blend/analysis'
import type { DeckChain } from './blend/deck-chain'
import { makeFixedTempoTarget } from './blend/fixed-tempo'

const track = (ref: string): Track => ({ ref, title: ref, artist: 'A', artists: [], album: null, duration_ms: 60_000,
  cover_url: null, url: null, explicit: false, available: true })
const analysis = (ref: string) => ({ ref, bpm: 75, bpmConf: 0.9, gridStable: true }) as BlendAnalysis

afterEach(() => {
  player['fixedTempo'] = null
  player['ctx'] = null
  player['audio'] = null
  player['chains'].clear()
  player['warmedFor'] = null
  player.context = null
  player.playing = false
  player.blendAnalysisOf = () => null
  vi.restoreAllMocks()
})

function prepareCrossfade(context: string | null, playbackRate: number) {
  player['ctx'] = {} as AudioContext
  player.tracks = [track('sc:7'), track('sc:8')]; player.order = [0, 1]; player.pos = 0
  player.context = context; player.playing = true; player.loading = false
  vi.spyOn(settings, 'get').mockImplementation((key) => key === 'audio.crossfade' ? 6 : false)
  const warm = vi.spyOn(api, 'streamUrl').mockResolvedValue({
    kind: 'file', url: 'http://127.0.0.1/test', quality: 'test', via: null, source: null,
  })
  const crossfade = vi.spyOn(player as unknown as { crossfade: (p: number, span: number) => Promise<void> }, 'crossfade')
    .mockResolvedValue(undefined)
  const audio = { playbackRate, duration: 60, ended: false } as HTMLAudioElement
  return { audio, tick: (mediaMs: number) => player['maybeCrossfade'](audio, mediaMs), crossfade, warm }
}

it('uses wall time, not file time, when a fixed-tempo track falls back to crossfade', () => {
  const { tick, crossfade } = prepareCrossfade('tempo:r', 2)
  player.blendAnalysisOf = analysis
  player['fixedTempo'] = { scope: 'tempo:r', target: makeFixedTempoTarget(analysis('sc:7'), 2)! }
  tick(46_000)
  expect(crossfade).not.toHaveBeenCalled()
  tick(48_100)
  expect(crossfade).toHaveBeenCalledWith(1, 6000)
})

it.each([0.5, 1, 2])('warms and fades at wall-clock thresholds with manual %s×', (playbackRate) => {
  const { tick, crossfade, warm } = prepareCrossfade(null, playbackRate)
  // 13 seconds until end: no warm-up; 7 seconds: warm only; 6 seconds: start the six-second fade.
  tick(60_000 - 13_000 * playbackRate)
  expect(warm).not.toHaveBeenCalled()
  tick(60_000 - 7_000 * playbackRate)
  expect(warm).toHaveBeenCalledExactlyOnceWith('sc:8', expect.objectContaining({ ref: 'sc:8' }))
  expect(crossfade).not.toHaveBeenCalled()
  tick(60_000 - 6_000 * playbackRate)
  expect(crossfade).toHaveBeenCalledExactlyOnceWith(1, 6000)
})

it.each([0, -1, NaN, Infinity])('falls back to 1× when playbackRate is %s', (playbackRate) => {
  const { tick, crossfade } = prepareCrossfade(null, playbackRate)
  tick(53_000)
  expect(crossfade).not.toHaveBeenCalled()
  tick(54_000)
  expect(crossfade).toHaveBeenCalledExactlyOnceWith(1, 6000)
})


it('takes the normal ended → next path once after a failed DJ start instead of restarting overlap', () => {
  const { audio, tick, crossfade, warm } = prepareCrossfade(null, 1)
  player['audio'] = audio
  player['chains'].set(audio, {} as DeckChain)
  vi.spyOn(player.blend, 'consider').mockReturnValue(false)
  vi.spyOn(player.blend, 'needsStraightHandoff').mockImplementation((a, b) => a === 'sc:7' && b === 'sc:8')
  const load = vi.spyOn(player as unknown as { load(autoplay: boolean): Promise<void> }, 'load').mockImplementation(async () => {
    // Native media stops reporting the old source as ended when the normal load takes ownership.
    player['audio'] = { ended: false } as HTMLAudioElement
  })
  for (const ms of [54_000, 55_000, 59_900]) tick(ms)
  expect(crossfade).not.toHaveBeenCalled()
  expect(warm).not.toHaveBeenCalled()
  expect(load).not.toHaveBeenCalled()
  Object.defineProperty(audio, 'ended', { value: true })
  player['onEnded']()
  player['onEnded']()
  expect(load).toHaveBeenCalledExactlyOnceWith(true, 0, false, 0, undefined, privateSession.mark())
  expect(player.pos).toBe(1)
})

it.each([
  { rate: 1, mixed: false }, { rate: 1.2, mixed: false },
  { rate: 1, mixed: true }, { rate: 0.85, mixed: true },
])('сохраняет $rate× и независимый тон на десяти переходах, разные сервисы $mixed', ({ rate, mixed }) => {
  const saved = { rate: tempo.rate, pitch: tempo.pitch, linked: tempo.linked, keep: tempo.keep }
  vi.useFakeTimers()
  vi.stubGlobal('window', globalThis)
  try {
    Object.assign(tempo, { rate, pitch: 2.5, linked: false, keep: true })
    const bpms = [145, 151, 155, 149, 143, 148, 152, 146, 150, 141, 147]
    player.tracks = bpms.map((_, i) => track((mixed && i % 2 ? 'ym:' : 'sc:') + i))
    player.order = bpms.map((_, i) => i)
    player.pos = 0
    player.context = 'tempo:ten'
    player.blendAnalysisOf = ref => ({ ...analysis(ref), bpm: bpms[Number(ref.slice(3))] })
    const target = makeFixedTempoTarget(player.blendAnalysisOf('sc:0')!, 1)
    player['fixedTempo'] = { scope: player.context, target }
    const before = { rate, pitch: 2.5, linked: false, keep: true }
    for (let i = 1; i < bpms.length; i++) {
      expect(tempo).toMatchObject(before)
      expect(player.speedTarget).toBe(rate)
      player['blendHost'].hold(true)
      player.pos = i
      const next = { playbackRate: rate * 1.035, paused: false } as HTMLAudioElement
      player['audio'] = next
      const setUserPitch = vi.fn()
      player['chains'].set(next, { setUserPitch } as unknown as DeckChain)
      player['blendHost'].hold(false)
      expect(next.playbackRate).toBe(rate)
      expect(next.preservesPitch).toBe(true)
      expect(setUserPitch).toHaveBeenCalledWith(2 ** (2.5 / 12))
      vi.advanceTimersByTime(2000)
      expect(next.playbackRate).toBe(rate)
      expect(player.fixedTempoPlaying).toBe(145)
      expect(tempo).toMatchObject(before)
    }
  } finally {
    Object.assign(tempo, saved)
    vi.unstubAllGlobals()
    vi.useRealTimers()
  }
})
