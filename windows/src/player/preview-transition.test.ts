import { afterEach, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { Mp3Framer, mp3Duration, parseMp3Start, type Mp3Start } from './mse/mp3'
import { api, type StreamUrl, type Track } from '../lib/api'
import { settings } from '../lib/settings.svelte'
import { toast } from '../lib/toast.svelte'
import type { DeckChain } from './blend/deck-chain'
import { player } from './player.svelte'
import * as mount from './mount-stream'

const own: StreamUrl = { kind: 'file', url: 'test', quality: 'test', via: null, source: null }
// reason describes the original service, not the audio playing on the replacement.
const reserve: StreamUrl = { ...own, via: { ref: 'sc:11', from: 'ym', service: 'sc', reason: 'preview' } }

function start(stream = reserve, expected = 180_000, fallback = true) {
  vi.useFakeTimers()
  vi.spyOn(settings, 'get').mockImplementation(key => ({
    'audio.fallback': fallback, 'audio.blend': true, 'audio.blend_type': 'filter', 'audio.crossfade': 6,
    'audio.gapless': true,
  } as Record<string, boolean | number | 'filter'>)[key] ?? false)
  const notice = vi.spyOn(toast, 'show').mockImplementation(() => {})
  const find = vi.spyOn(api, 'streamFallback').mockResolvedValue(own)
  vi.spyOn(api, 'streamUrl').mockResolvedValue(own)
  const a = Object.assign(new EventTarget(), { duration: NaN, ended: false, currentTime: 0, playbackRate: 1, readyState: 1, src: 'test', pause: vi.fn(), play: vi.fn().mockResolvedValue(undefined), load: vi.fn(), removeAttribute: vi.fn() })
  const el = a as unknown as HTMLAudioElement
  player.tracks = [{ ref: 'ym:1', artist: 'G19', title: 'Wormganger', duration_ms: expected },
    { ref: 'sc:2', title: 'B', duration_ms: 180_000 }] as Track[]
  player.order = [0, 1]; player.pos = 0
  player['audio'] = el
  player['rateSource'] = { el, ref: 'ym:1' }
  player['listen'](el)
  player['ctx'] = {} as AudioContext
  player['chains'].set(el, {} as DeckChain)
  player['loadToken']++
  player.loading = false
  player.error = null
  player.playing = true
  player.durationMs = expected
  player['announce'](stream, 'ym:1')
  notice.mockClear()
  const plan = vi.spyOn(player.blend, 'consider').mockReturnValue(false)
  const abort = vi.spyOn(player.blend, 'abort')
  const transport = player as unknown as {
    crossfade(pos: number, span: number): Promise<void>
    load(autoplay: boolean): Promise<void>
    attach(s: StreamUrl, ref: string, token: number, intent: { startMs: number }): Promise<void>
  }
  const fade = vi.spyOn(transport, 'crossfade').mockResolvedValue()
  const load = vi.spyOn(transport, 'load').mockImplementation(async () => {
    player['loadToken']++
    player['audio'] = { ended: false } as HTMLAudioElement
  })
  const attach = vi.spyOn(transport, 'attach').mockImplementation(async (_s, ref) => {
    player['rateSource'] = { el, ref }
    a.ended = false
  })
  const duration = (seconds: number) => {
    a.duration = seconds
    a.dispatchEvent(new Event('durationchange'))
  }
  const tick = (seconds: number) => {
    a.currentTime = seconds
    player['maybeCrossfade'](el, seconds * 1000)
  }
  const end = () => {
    a.currentTime = 30
    a.ended = true
    a.dispatchEvent(new Event('ended'))
  }
  return { a, duration, tick, end, plan, abort, fade, load, attach, find, notice }
}

afterEach(() => {
  player['rateSource'] = null
  player['audio'] = null; player['ctx'] = null; player['chains'].clear()
  player['warmedFor'] = null; player['startedAt'] = 0; player['fallbackShown'] = null
  player.playing = false; player.loading = false; player.via = null
  vi.restoreAllMocks(); vi.useRealTimers()
})

it.each([reserve])('Wormganger: no Filter or overlap on 30s non-Yandex stream via $via', async stream => {
  const h = start(stream)
  h.duration(30)
  for (const second of [13, 18, 24, 29.9]) h.tick(second)
  expect(h.plan).not.toHaveBeenCalled()
  expect(h.fade).not.toHaveBeenCalled()
  expect(player.pos).toBe(0)
  expect(h.find).not.toHaveBeenCalled()
  h.find.mockResolvedValue(stream.via ? own : reserve)
  h.end(); h.end()
  await vi.advanceTimersByTimeAsync(1)
  expect(h.find).toHaveBeenCalledExactlyOnceWith('ym:1', expect.anything(), stream.via?.ref ?? 'ym:1')
  expect(h.attach).toHaveBeenCalledExactlyOnceWith(expect.anything(), 'ym:1', expect.any(Number), expect.objectContaining({ startMs: 30_000 }))
  expect(h.load).not.toHaveBeenCalled()
  expect(player.pos).toBe(0)
  h.duration(180); player.loading = false; h.tick(175)
  expect(h.plan).toHaveBeenCalledOnce()
  expect(h.fade).toHaveBeenCalledOnce()
})

it.each(['disabled', 'missing', 'same', 'preview'])('other service explicit preview, %s: advance once at ended', async reason => {
  const h = start({ ...reserve, via: { ...reserve.via!, from: 'sc', service: 'yt', ref: 'yt:11' }, preview: true }, 30_000, reason !== 'disabled')
  player.tracks[0].ref = 'sc:1'
  player['rateSource'] = { el: player['audio']!, ref: 'sc:1' }
  if (reason === 'missing') h.find.mockRejectedValue(new Error('missing'))
  if (reason === 'same') h.find.mockResolvedValue({ ...reserve, via: { ...reserve.via!, from: 'sc', service: 'yt', ref: 'yt:11' } })
  if (reason === 'preview') h.find.mockResolvedValue({ ...own, preview: true })
  h.tick(24); h.duration(30); h.tick(29.9)
  expect(h.plan).not.toHaveBeenCalled()
  expect(h.fade).not.toHaveBeenCalled()
  expect(h.load).not.toHaveBeenCalled()
  h.end(); h.end()
  await vi.advanceTimersByTimeAsync(1)
  expect(h.find).toHaveBeenCalledTimes(reason === 'disabled' ? 0 : 1)
  expect(h.attach).not.toHaveBeenCalled()
  expect(h.load).toHaveBeenCalledOnce()
  expect(h.notice).toHaveBeenCalledWith('Только отрывок')
  expect(player.pos).toBe(1)
})

it('waits for duration, cancels an obsolete plan when duration shrinks', () => {
  const h = start()
  h.tick(175)
  expect(h.plan).not.toHaveBeenCalled()
  h.duration(180); h.tick(13)
  expect(h.plan).toHaveBeenCalledOnce()
  h.duration(30); h.tick(24)
  expect(h.abort).toHaveBeenCalled()
  expect(h.plan).toHaveBeenCalledOnce()
  expect(h.fade).not.toHaveBeenCalled()
})

it.each([30, 180])('full %ss replacement retains normal scheduling and crossfade', seconds => {
  const h = start(reserve, seconds * 1000)
  h.duration(seconds); h.tick(seconds - 6)
  expect(h.plan).toHaveBeenCalledOnce()
  expect(h.fade).toHaveBeenCalledWith(1, 6000)
})

it('manual Next wins over late continuation and old ended events', async () => {
  const h = start()
  let resolve!: (s: StreamUrl) => void
  h.find.mockImplementation(() => new Promise(done => { resolve = done }))
  h.duration(30); h.end()
  expect(player.pos).toBe(0)
  await player.next()
  resolve(own); await vi.advanceTimersByTimeAsync(1)
  h.end()
  expect(h.attach).not.toHaveBeenCalled()
  expect(h.load).toHaveBeenCalledOnce()
  expect(player.pos).toBe(1)
})

it('still looks for full A when the second media retry found a preview', async () => {
  const h = start()
  player['fallbackTried'] = player['loadToken']
  player['fallbackCount'] = 2
  h.duration(30); h.end(); h.end()
  await vi.advanceTimersByTimeAsync(1)
  expect(h.find).toHaveBeenCalledExactlyOnceWith('ym:1', expect.anything(), 'sc:11')
  expect(h.attach).toHaveBeenCalledOnce()
  expect(h.load).not.toHaveBeenCalled()
})

it.each(['сбой', 'отрывок', 'вручную'])('конец трека передаёт отдельный признак технического отказа (%s)', async reason => {
  const h = start(reserve, 180_000, false)
  const ended = vi.fn()
  const off = player.onTrackEnd(ended)
  try {
    player['startedAt'] = Date.now()
    player['listenedMs'] = 10_000
    if (reason === 'отрывок') {
      h.duration(30)
      h.end()
    } else {
      h.duration(180)
      if (reason === 'сбой') player['onError']('сеть')
      await player.next()
    }
    expect(ended).toHaveBeenCalledExactlyOnceWith(player.tracks[0], 10_000, reason !== 'отрывок', reason !== 'вручную')
  } finally {
    off()
    player.error = null
    player['listenedMs'] = 0
  }
})


it.each([own, { ...own, signal: { cached: false, container: null, service: 'ym' as const } }])('marked/reliably short Yandex media is released once and never advances queue', async stream => {
  const h = start(stream)
  h.duration(30)
  expect(h.a.pause).toHaveBeenCalledOnce()
  expect(h.a.removeAttribute).toHaveBeenCalledWith('src')
  expect(player.error).toBe('Только отрывок')
  expect(player.pos).toBe(0)
  expect(player.speedDeck).toBeNull()
  expect(player.startLyricLoop(0, 1000)).toBe(false)
  h.end(); h.end(); h.duration(30)
  await vi.advanceTimersByTimeAsync(1)
  expect(h.a.pause).toHaveBeenCalledOnce()
  expect(h.find).not.toHaveBeenCalled()
  expect(h.load).not.toHaveBeenCalled()
  await player.next()
  expect(player.pos).toBe(1)
  expect(h.load).toHaveBeenCalledOnce()
})

it('unknown and genuine short Yandex recording are not previews by duration', () => {
  const h = start(own, 30_000)
  h.duration(NaN)
  expect(player.error).toBeNull()
  h.duration(30)
  expect(player.error).toBeNull()
  expect(h.a.pause).not.toHaveBeenCalled()
})


it.each([true, false])('attach refuses Yandex before play (explicit=$0)', async explicit => {
  const stream = { ...own, preview: explicit }
  const h = start(stream)
  const token = player['loadToken']
  h.attach.mockRestore()
  const m = vi.spyOn(mount, 'mountStream').mockImplementation(async () => { h.a.duration = 30; return null })
  vi.spyOn(player as unknown as { applySpeed(): void }, 'applySpeed').mockImplementation(() => {})
  const intent = { autoplay: true, startMs: 0, issued: false, done: Promise.resolve(), finish: vi.fn() }
  player['pendingLoad'] = intent
  try {
    await player['attach'](stream, 'ym:1', token, intent)
    expect(m).toHaveBeenCalledTimes(explicit ? 0 : 1)
    expect(h.a.play).not.toHaveBeenCalled()
    expect(player.error).toBe('Только отрывок')
    expect(intent.issued).toBe(false)
  } finally { player['pendingLoad'] = null }
})


it('stale Xing count in a synthetic concatenated MP3 is not a measured preview extent', () => {
  // The repository fixture is a generated tone, not a recording. Repeating its audio frames
  // without rewriting Xing reproduces an underestimated MSE duration without media playback.
  const file = new Uint8Array(readFileSync(new URL('./mse/fixtures/tone-vbr.mp3', import.meta.url)))
  const startInfo = parseMp3Start(file) as Mp3Start
  const frames = file.subarray(startInfo.firstAudio)
  const framer = new Mp3Framer(startInfo.head, startInfo.firstAudio, 0)
  let count = 0
  for (let i = 0; i < 60; i++) count += framer.push(frames).length
  count += framer.end().length
  const measured = count * startInfo.head.samples / startInfo.head.sampleRate
  const declared = mp3Duration(startInfo, null)
  expect(measured).toBeGreaterThan(180)
  expect(declared).toBeLessThan(4)
  const h = start(own, measured * 1000)
  h.a.src = 'blob:synthetic-stale-xing'
  h.duration(declared)
  expect(player.error).toBeNull()
  expect(h.a.pause).not.toHaveBeenCalled()
  expect(player.pos).toBe(0)
})
