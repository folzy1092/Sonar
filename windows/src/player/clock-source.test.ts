import { afterEach, expect, it, vi } from 'vitest'
import { mountFile } from './mse/mse-stream'
import type { StreamUrl, Track } from '../lib/api'
import { player } from './player.svelte'

vi.mock('./mse/mse-stream', async (importOriginal) => ({
  ...await importOriginal<typeof import('./mse/mse-stream')>(),
  mountFile: vi.fn(),
}))

const track = (ref: string): Track => ({ ref, title: ref, artist: '', artists: [], album: null, duration_ms: 92_000,
  cover_url: null, url: null, explicit: false, available: true })

afterEach(() => {
  player['audio'] = null
  player['rateSource'] = null
  player['clock'].seek(0)
  player.tracks = []
  player.order = []
  player.pos = 0
  player.playing = false
  player.loading = false
  vi.unstubAllGlobals()
})

it.each(['sc:old', 'sc:new'])('rejects an old timeupdate on a reused element while switching to %s', ref => {
  vi.stubGlobal('HTMLMediaElement', { HAVE_NOTHING: 0 })
  const media = Object.assign(new EventTarget(), { readyState: 4, currentTime: 63.5 })
  const audio = media as unknown as HTMLAudioElement
  player['audio'] = audio
  player['listen'](audio)
  player.tracks = [track('sc:old'), track(ref)]
  player.order = [0, 1]
  player.durationMs = 92_000
  player['rateSource'] = { el: audio, ref: 'sc:old' }
  player['place'](63_500)
  expect(player.frameMs()).toBe(63_500)

  // A new load owns the logical track, but the reused native element still holds A.
  player.pos = 1
  player['rateSource'] = null
  player.loading = true
  player['place'](0)
  media.dispatchEvent(new Event('timeupdate'))
  expect(player.positionMs).toBe(0)
  expect(player.frameMs()).toBe(0)

  // The actual new source reports its position. Both textual time and visual frame must move together.
  player['rateSource'] = { el: audio, ref }
  media.currentTime = 1
  media.dispatchEvent(new Event('timeupdate'))
  expect(player.positionMs).toBe(1000)
  expect(player.frameMs()).toBe(1000)
})

it('preserves restored HLS seek until the attached media has metadata', () => {
  vi.stubGlobal('HTMLMediaElement', { HAVE_NOTHING: 0 })
  const media = Object.assign(new EventTarget(), { readyState: 0, currentTime: 0 })
  const audio = media as unknown as HTMLAudioElement
  player['audio'] = audio
  player['listen'](audio)
  player.tracks = [track('sc:restored')]
  player.order = [0]
  player.durationMs = 92_000
  player['rateSource'] = { el: audio, ref: 'sc:restored' }
  player.loading = true
  // HLS attachment returns before metadata. Keep the requested position, not currentTime=0.
  player['place'](25_000)
  media.dispatchEvent(new Event('timeupdate'))
  expect(player.positionMs).toBe(25_000)
  expect(player.frameMs()).toBe(25_000)

  media.readyState = 4
  media.currentTime = 25.25
  media.dispatchEvent(new Event('timeupdate'))
  expect(player.positionMs).toBe(25_250)
  expect(player.frameMs()).toBe(25_250)
})

it.each(['sc:old', 'sc:new'])('поздняя длительность старого потока не ограничивает перемотку %s', ref => {
  vi.stubGlobal('HTMLMediaElement', { HAVE_NOTHING: 0 })
  const media = Object.assign(new EventTarget(), { readyState: 4, duration: 30, currentTime: 0 })
  const audio = media as unknown as HTMLAudioElement
  player['audio'] = audio
  player['listen'](audio)
  player.tracks = [track('sc:old'), track(ref)]
  player.order = [0, 1]
  player.pos = 1
  player.loading = true
  player.durationMs = 92_000
  player['rateSource'] = null
  media.dispatchEvent(new Event('durationchange'))
  expect(player.durationMs).toBe(92_000)
  player.seek(70_000, false)
  expect(player.positionMs).toBe(70_000)

  player['rateSource'] = { el: audio, ref }
  media.duration = 94
  media.dispatchEvent(new Event('durationchange'))
  expect(player.durationMs).toBe(94_000)
})

it.each([[1, 94_000], [0, 92_000]])('при подключении MSE учитывает только готовые метаданные (readyState %i)', async (readyState, expected) => {
  vi.stubGlobal('HTMLMediaElement', { HAVE_NOTHING: 0 })
  const media = Object.assign(new EventTarget(), { readyState, duration: 0, currentTime: 0, playbackRate: 1 })
  const audio = media as unknown as HTMLAudioElement
  player['audio'] = audio
  player['listen'](audio)
  player.tracks = [track('sc:mounted')]
  player.order = [0]
  player.pos = 0
  player.durationMs = 92_000
  const intent = { autoplay: false, startMs: 4000, issued: false, done: Promise.resolve(), finish() {} }
  player['pendingLoad'] = intent
  vi.mocked(mountFile).mockImplementationOnce(async () => {
    media.duration = 94
    media.dispatchEvent(new Event('durationchange'))
    expect(player.durationMs).toBe(92_000)
  })
  try {
    await player['attach']({ kind: 'file', url: 'fixture', quality: 'mp3' } as StreamUrl,
      'sc:mounted', player['loadToken'], intent)
    expect(player.durationMs).toBe(expected)
    expect(player.positionMs).toBe(4000)
  } finally {
    player['pendingLoad'] = null
  }
})
