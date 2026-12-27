import { offline } from '../lib/offline.svelte'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { api, type StreamUrl, type Track } from '../lib/api'
import { settings } from '../lib/settings.svelte'
import { player } from './player.svelte'

const track = (ref: string): Track => ({ ref, title: ref, artist: 'A', artists: [], album: null, duration_ms: 60_000,
  cover_url: 'https://example.invalid/art.jpg', url: null, explicit: false, available: true })
const stream = (ref: string): StreamUrl => ({ kind: 'file', url: `http://localhost/${ref}`, quality: 'test', via: null, source: null })
function deck(src = '') {
  const d = { src, paused: !src, currentTime: 0, playbackRate: 1, defaultPlaybackRate: 1, preservesPitch: true,
    play: vi.fn(async () => { d.paused = false }), pause: vi.fn(() => { d.paused = true }),
    removeAttribute: vi.fn(() => { d.src = '' }), load: vi.fn() }
  return d
}
const el = (d: ReturnType<typeof deck>) => d as unknown as HTMLAudioElement
function start() {
  const a = deck('old'), b = deck()
  player['decks'] = [el(a), el(b)]; player['audio'] = el(a)
  player.tracks = ['sc:a', 'sc:b', 'sc:c'].map(track); player.order = [0, 1, 2]; player.pos = 0
  player.playing = true
  let resolve!: (value: StreamUrl) => void
  const delayed = new Promise<StreamUrl>(done => { resolve = done })
  vi.spyOn(api, 'streamUrl').mockImplementation(async (ref) => ref === 'sc:b' ? delayed : stream(ref))
  const gain = vi.spyOn(player as unknown as { gainTo(a: HTMLAudioElement, v: number, sec: number): void }, 'gainTo')
  const pending = player['crossfade'](1, 6000)
  return { a, b, gain, pending, ready: () => resolve(stream('sc:b')) }
}
beforeEach(() => {
  vi.useFakeTimers()
  vi.spyOn(api, 'mediaUpdate').mockResolvedValue(undefined)
  vi.spyOn(api, 'savePlayerState').mockResolvedValue(undefined)
  vi.spyOn(api, 'setSetting').mockResolvedValue(undefined)
  vi.spyOn(api, 'trackSound').mockResolvedValue(null)
  vi.spyOn(api, 'recentKeep').mockResolvedValue(undefined)
  vi.spyOn(api, 'fillTracks').mockResolvedValue({ tracks: [], failed: [] })
})
afterEach(() => {
  player['endFade'](); player['audio'] = null; player['decks'] = []; player.tracks = []; player.order = []; player.pos = 0
  player.playing = false; player.loading = false; player['startedAt'] = 0
  vi.useRealTimers(); vi.restoreAllMocks()
})
it.each(['pause','stop','toggle'])('SMTC и трей · %s пока B загружается останавливает A и не запускает B', async key => {
  const { a,b,ready,pending } = start()
  player.mediaControl(key)
  expect(a.paused).toBe(true)
  ready()
  await pending
  expect(player.current?.ref).toBe('sc:b')
  expect(b.play).not.toHaveBeenCalled()
  expect(player.playing).toBe(false)
})

it('SMTC · к принятой B применяется последняя корректная перемотка', async () => {
  const { a,b,ready,pending } = start()
  for (const key of ['seek:1100', 'seek:8100', 'seek:-1', 'seek:', 'seek:NaN', 'seek:9007199254740993']) player.mediaControl(key)
  expect(a.paused).toBe(true)
  ready()
  await pending
  expect(b.currentTime).toBe(8.1)
  expect(b.play).toHaveBeenCalledOnce()
})

it('пауза пока B загружается: A останавливается сразу, B остается на паузе до «Играть»', async () => {
  const { a, b, ready, pending } = start()
  player.command('pause')
  const stoppedImmediately = a.paused
  ready(); await pending
  expect([stoppedImmediately, b.play.mock.calls.length, player.playing]).toEqual([true, 0, false])
  expect(player.current?.ref).toBe('sc:b'); expect(b.src).toBe(stream('sc:b').url)
  await player.command('play'); expect(b.play).toHaveBeenCalledTimes(1)
})
it('последняя перемотка пока источник B еще неизвестен применяется к B, хвост A останавливается', async () => {
  const { a, b, ready, pending } = start()
  player.seek(7500); player.seek(13_000)
  const stoppedImmediately = a.paused
  ready(); await pending
  expect([stoppedImmediately, b.currentTime, b.play.mock.calls.length]).toEqual([true, 13, 1])
  expect(player['fading']).toBeNull()
})
it('вперед к C: позднее завершение B не меняет усиление, источник или таймер C', async () => {
  const { a, b, gain, ready, pending } = start()
  await player.command('next'); const stoppedImmediately = a.paused
  gain.mockClear(); ready(); await pending
  expect([stoppedImmediately, b.src, player.current?.ref]).toEqual([true, stream('sc:c').url, 'sc:c'])
  expect(gain).not.toHaveBeenCalled(); expect(player['fading']).toBeNull()
})
it('обычный переход без вмешательства: старая дека останавливается по окончании затухания', async () => {
  const { a, b, ready, pending } = start()
  expect(a.paused).toBe(false); ready(); await pending
  expect(a.paused).toBe(false); expect(b.paused).toBe(false)
  vi.advanceTimersByTime(6250)
  expect(a.paused).toBe(true); expect(b.paused).toBe(false)
})

it('перемотка, затем пауза до появления B: кнопка и звук остаются на паузе, позиция сохранена', async () => {
  const { a, b, ready, pending } = start()
  player.seek(7000); player.command('pause'); ready(); await pending
  expect([a.paused, b.paused, b.currentTime, player.playing]).toEqual([true, true, 7, false])
  await player.command('toggle')
  expect(b.play).toHaveBeenCalledTimes(1)
})

it('пауза и два «Играть» до ответа сервиса не запрашивают B повторно', async () => {
  const { b, ready, pending } = start()
  player.command('pause')
  const first = player.command('play'), second = player.command('play')
  ready(); await Promise.all([pending, first, second])
  expect(api.streamUrl).toHaveBeenCalledTimes(1)
  expect(b.play).toHaveBeenCalledTimes(1)
})
it.each(['pause', 'next'] as const)('прерванный ручной Play не ставит ошибку после %s', async cmd => {
  const { b, ready, pending } = start()
  player.command('pause'); ready(); await pending
  let fail!: (e: Error) => void
  b.play.mockImplementationOnce(() => new Promise<void>((_, reject) => { fail = reject }))
  const manual = player.command('play')
  await player.command(cmd)
  fail(new DOMException('interrupted', 'AbortError'))
  await manual
  expect(player.error).toBeNull()
  expect(player.current?.ref).toBe(cmd === 'next' ? 'sc:c' : 'sc:b')
})
it('поздний успех ручного Play не возобновляет сведение после паузы', async () => {
  const { b, ready, pending } = start()
  player.command('pause'); ready(); await pending
  let complete!: () => void
  b.play.mockImplementationOnce(() => new Promise<void>(resolve => { complete = resolve }))
  const resume = vi.spyOn(player['blend'], 'resume')
  const manual = player.command('play')
  player.command('pause'); complete(); await manual
  expect(resume).not.toHaveBeenCalled()
})

it('пока B ищет резерв, A еще слышен; затухание стартует после готовности резерва', async () => {
  const { a, b, gain, ready, pending } = start()
  const original = settings.get.bind(settings)
  vi.spyOn(settings, 'get').mockImplementation(key => key === 'audio.fallback' ? true : original(key))
  let fallback!: (stream: StreamUrl) => void
  let fallbackStarted!: () => void
  const started = new Promise<void>(resolve => { fallbackStarted = resolve })
  vi.spyOn(api, 'streamFallback').mockImplementation(() => new Promise<StreamUrl>(resolve => {
    fallback = resolve; fallbackStarted()
  }))
  let recovery!: Promise<void>
  b.play.mockImplementationOnce(async () => {
    recovery = player['onMediaError']('ошибка источника')
    throw new Error('ошибка источника')
  })
  ready(); await started; await vi.advanceTimersByTimeAsync(0)
  const playedWhileWaiting = !a.paused
  fallback(stream('sc:reserve')); await recovery; await pending
  expect(playedWhileWaiting).toBe(true)
  expect(gain).toHaveBeenCalledWith(el(a), 0, 6)
  expect(b.src).toBe(stream('sc:reserve').url)
  vi.advanceTimersByTime(6250)
  expect(a.paused).toBe(true); expect(b.paused).toBe(false)
})

it('пауза и новое воспроизведение во время play() B: старая отмена не ломает новый старт', async () => {
  const { b, ready, pending } = start()
  let reject!: (e: Error) => void, entered!: () => void
  const started = new Promise<void>(done => { entered = done })
  b.play.mockImplementationOnce(() => new Promise<void>((_, fail) => { reject = fail; entered() }))
  ready(); await started
  player.command('pause')
  await player.command('play')
  reject(new DOMException('interrupted', 'AbortError')); await pending
  expect(b.play).toHaveBeenCalledTimes(2)
  expect(b.paused).toBe(false); expect(player.error).toBeNull()
})

it('остановленная загрузка освобождает ожидающий Play; после восстановления доступа Toggle запускает только свежий B', async () => {
  const { b, ready, pending } = start()
  const joined = player.command('play')
  player.setInstalledBuildBlocked(true)
  expect(player.playing).toBe(false)
  await joined
  await player.command('play'); expect(api.streamUrl).toHaveBeenCalledTimes(1)
  player.setInstalledBuildBlocked(false)
  vi.mocked(api.streamUrl).mockResolvedValueOnce(stream('sc:fresh'))
  await player.command('toggle')
  expect(b.src).toBe(stream('sc:fresh').url)
  ready(); await pending
  expect(b.play).toHaveBeenCalledTimes(1); expect(b.src).toBe(stream('sc:fresh').url)
})

it('O02 · переход в офлайн отменяет запоздалый источник B даже после восстановления сети', async () => {
  const { a, b, pending, ready } = start()
  const refs = offline.refs
  try {
    offline.refs = new Set(['sc:c'])
    offline.on = true
    player['goOffline']()
    offline.on = false
    ready()
    await pending
    expect(b.play).not.toHaveBeenCalled()
    expect(a.paused).toBe(true)
    expect(player.current?.ref).toBe('sc:b')
    expect(player.loading).toBe(false)
  } finally { offline.on = false; offline.refs = refs }
})

it('O02 · обрыв при звучащей локальной B не останавливает её вместе с сетевым хвостом A', async () => {
  const { a,b,ready,pending } = start()
  const refs = offline.refs
  try {
    ready(); await pending
    offline.refs = new Set(['sc:b','sc:c'])
    offline.on = true
    player['goOffline']()
    expect(a.paused).toBe(true)
    expect(b.paused).toBe(false)
    expect(b.play).toHaveBeenCalledOnce()
    expect(player.current?.ref).toBe('sc:b')
  } finally { offline.on = false; offline.refs = refs }
})

it('O02 · выключение офлайна при затухании возвращает громкость и отменяет старую паузу', async () => {
  const { b,ready,pending,gain } = start()
  const refs = offline.refs
  try {
    ready(); await pending
    player['endFade']()
    offline.refs = new Set()
    offline.on = true
    player['goOffline']()
    offline.on = false
    player['leaveOffline']()
    vi.advanceTimersByTime(1600)
    expect(b.paused).toBe(false)
    expect(gain).toHaveBeenLastCalledWith(b,1,0.12)
  } finally { offline.on = false; offline.refs = refs }
})

it('O02 · окончание при уходе в офлайн не запускает следующий трек и не повторяет текущий', async () => {
  const { b,ready,pending } = start()
  const refs = offline.refs
  try {
    ready(); await pending
    player['endFade']()
    offline.refs = new Set(['sc:c'])
    offline.on = true
    player['goOffline']()
    Object.assign(b,{ ended:true, currentTime:60 })
    player['onEnded']()
    vi.advanceTimersByTime(1600)
    expect(player.current?.ref).toBe('sc:b')
    expect(b.paused).toBe(true)
    expect(b.src).toBe('')
  } finally { offline.on = false; offline.refs = refs }
})

it('O02 · офлайн оставляет играющий A из кэша без перемотки и второго play, пока сеть готовит B', async () => {
  const refs = offline.refs
  player.entryIds = [41,42,43]
  const { a,b,ready,pending } = start()
  try {
    a.currentTime = 53
    offline.refs = new Set(['sc:a','sc:c'])
    offline.on = true
    player['goOffline']()
    ready(); await pending
    expect(player.current?.ref).toBe('sc:a')
    expect(player.positionMs).toBe(53000)
    expect(player.upNext.map(t => t.ref)).toEqual(['sc:c'])
    expect(a.paused).toBe(false)
    expect(a.play).not.toHaveBeenCalled()
    expect(b.play).not.toHaveBeenCalled()
  } finally {
    player.entryIds = []
    player['setPlaying'](false)
    offline.on = false
    offline.refs = refs
  }
})

it('O02 · прерывает HLS до конца затухания, возобновляет только свою загрузку', async () => {
  const { ready,pending } = start()
  const refs = offline.refs
  const hls = { stopLoad:vi.fn(), startLoad:vi.fn(), destroy:vi.fn() }
  try {
    ready(); await pending
    player['endFade']()
    player['hls'] = hls as unknown as NonNullable<typeof player['hls']>
    offline.refs = new Set()
    offline.on = true
    player['goOffline']()
    expect(hls.stopLoad).toHaveBeenCalledOnce()
    offline.on = false
    player['leaveOffline']()
    expect(hls.startLoad).toHaveBeenCalledOnce()
    offline.on = true
    player['goOffline']()
    vi.advanceTimersByTime(1500)
    expect(hls.destroy).toHaveBeenCalledOnce()
    offline.on = false
    player['leaveOffline']()
    expect(hls.startLoad).toHaveBeenCalledOnce()
  } finally { player['hls'] = null; offline.on = false; offline.refs = refs }
})
