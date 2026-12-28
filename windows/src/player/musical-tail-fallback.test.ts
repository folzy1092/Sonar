import { afterEach, expect, it, vi } from 'vitest'
import { api, type Track } from '../lib/api'
import { settings } from '../lib/settings.svelte'
import { privateSession } from '../lib/private-session.svelte'
import { player } from './player.svelte'
import { sleep } from './sleep.svelte'

const track = (ref: string, duration_ms: number): Track => ({ ref, title: ref, artist: 'A', artists: [], album: null,
  duration_ms, cover_url: null, url: null, explicit: false, available: true })

afterEach(() => {
  player['audio'] = null
  player['ctx'] = null
  player['warmedFor'] = null
  player.playing = false
  player.tracks = []
  player.order = []
  vi.restoreAllMocks()
})

it.each([400, 1800])('ограничивает запасное перекрытие для джингла B длиной %i мс', duration => {
  player['ctx'] = {} as AudioContext
  player.tracks = [track('sc:a', 60000), track('sc:b', duration)]
  player.order = [0, 1]
  player.pos = 0
  player.playing = true
  player.loading = false
  const audio = { playbackRate: 1, duration: 60, ended: false } as HTMLAudioElement
  player['audio'] = audio
  vi.spyOn(settings, 'get').mockImplementation(key => key === 'audio.crossfade' ? 6 : false)
  vi.spyOn(api, 'streamUrl').mockResolvedValue({ kind: 'file', url: 'http://127.0.0.1/test', quality: '', via: null, source: null })
  const crossfade = vi.spyOn(player as unknown as { crossfade(p: number, span: number): Promise<void> }, 'crossfade').mockResolvedValue()
  const load = vi.spyOn(player as unknown as { load(play: boolean): Promise<void> }, 'load').mockResolvedValue()
  player['maybeCrossfade'](audio, 54000)
  expect(crossfade).not.toHaveBeenCalled()
  player['maybeCrossfade'](audio, 59750)
  if (duration === 1800) {
    expect(crossfade).toHaveBeenCalledExactlyOnceWith(1, 300)
  } else {
    expect(crossfade).not.toHaveBeenCalled()
    Object.defineProperty(audio, 'ended', { value: true })
    player['onEnded']()
    expect(load).toHaveBeenCalledExactlyOnceWith(true, 0, false, 0, undefined, privateSession.mark())
    expect(player.pos).toBe(1)
  }
})

it('до конца трека не начинает кроссфейд и не перескакивает на B в скрытом окне', () => {
  vi.useFakeTimers()
  try {
    player['ctx'] = {} as AudioContext
    player.tracks = [track('sc:a', 60000), track('sc:b', 60000)]
    player.order = [0, 1]
    player.pos = 0
    player.playing = true
    player.positionMs = 54000
    player.durationMs = 60000
    const audio = { playbackRate: 1, duration: 60, ended: true } as HTMLAudioElement
    player['audio'] = audio
    const fade = vi.spyOn(player as unknown as { crossfade(p: number, span: number): Promise<void> }, 'crossfade').mockResolvedValue()
    const pause = vi.spyOn(player, 'pauseHere').mockImplementation(() => {})
    const next = vi.spyOn(player, 'next').mockResolvedValue(undefined)
    vi.spyOn(settings, 'get').mockImplementation(key => key === 'audio.crossfade' ? 6 : false)
    sleep.startEndOfTrack()
    player['maybeCrossfade'](audio, 55000)
    // До первого тика таймера в фоне уже пришёл ended.
    player['onEnded']()
    expect(fade).not.toHaveBeenCalled()
    expect(next).not.toHaveBeenCalled()
    expect(pause).toHaveBeenCalledOnce()
    expect(sleep.active).toBe(false)
    expect(player.pos).toBe(0)
  } finally {
    sleep.cancel()
    vi.clearAllTimers()
    vi.useRealTimers()
    player.durationMs = 0
    player.positionMs = 0
  }
})
