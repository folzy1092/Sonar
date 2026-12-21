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

it('комната только готовит дек, звук запускает следующее решение синхронизации', async () => {
  const a = deck()
  player['decks'] = [el(a)]
  player['audio'] = el(a)
  vi.spyOn(api, 'streamUrl').mockImplementation(async (ref) => stream(ref))
  vi.spyOn(api, 'cacheTracks').mockResolvedValue(undefined)
  try {
    await player.playList([track('sc:a')], 0, 'room:fixture')
    expect(a.src).toBe(stream('sc:a').url)
    expect(a.play).not.toHaveBeenCalled()
    await player.play(false)
    expect(a.play).toHaveBeenCalledTimes(1)
  } finally {
    player.context = null
  }
})

it('приоритет клипа, команда комнаты, внутренняя коррекция и выход', async () => {
  const a = deck('playing')
  player['audio'] = el(a)
  player.durationMs = 60_000
  player.context = 'room:fixture'
  const room = vi.fn(() => true)
  player.roomCommandHook = room
  try {
    player.commandHook = () => true
    await player.command('pause')
    expect(room).not.toHaveBeenCalled()
    player.commandHook = null
    await player.command('toggle')
    player.seek(300.4)
    expect(room.mock.calls).toEqual([['toggle'], [{ type: 'seek', position_ms: 300 }]])
    player.seek(4000, false)
    expect(a.currentTime).toBe(4)
    player.context = 'favorites'
    await player.command('pause')
    expect(a.paused).toBe(true)
    expect(room).toHaveBeenCalledTimes(2)
  } finally {
    player.context = null
    player.commandHook = null
    player.roomCommandHook = null
  }
})
