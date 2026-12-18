import { afterEach, expect, it, vi } from 'vitest'
import { api, type Track } from '../lib/api'
import { settings } from '../lib/settings.svelte'
import { player } from './player.svelte'
import type { BlendAnalysis } from './blend/analysis'
import { makeFixedTempoTarget } from './blend/fixed-tempo'
const track = (ref: string): Track => ({ ref, title: ref, artist: 'A', artists: [], album: null, duration_ms: 60_000,
  cover_url: null, url: null, explicit: false, available: true })
const analysis = (ref: string) => ({ ref, bpm: 75, bpmConf: 0.9, gridStable: true }) as BlendAnalysis
afterEach(() => { player['fixedTempo'] = null; player['ctx'] = null; vi.restoreAllMocks() })
it('uses wall time, not file time, when a fixed-tempo track falls back to crossfade', () => {
  player['ctx'] = {} as AudioContext
  player.tracks = [track('sc:7'), track('sc:8')]; player.order = [0, 1]; player.pos = 0
  player.context = 'tempo:r'; player.playing = true; player.loading = false
  player.blendAnalysisOf = analysis
  player['fixedTempo'] = { scope: 'tempo:r', target: makeFixedTempoTarget(analysis('sc:7'), 2)! }
  vi.spyOn(settings, 'get').mockImplementation((key) => key === 'audio.crossfade' ? 6 : false)
  vi.spyOn(api, 'streamUrl').mockResolvedValue({ kind: 'file', url: 'http://127.0.0.1/test', quality: 'test', via: null, source: null })
  const request = vi.spyOn(player as unknown as { crossfade: (p: number, span: number) => Promise<void> }, 'crossfade').mockResolvedValue(undefined)
  const audio = { playbackRate: 2, duration: 60 } as HTMLAudioElement
  player['maybeCrossfade'](audio, 46_000)
  expect(request).not.toHaveBeenCalled()
  player['maybeCrossfade'](audio, 48_100)
  expect(request).toHaveBeenCalledWith(1, 6000)
})
