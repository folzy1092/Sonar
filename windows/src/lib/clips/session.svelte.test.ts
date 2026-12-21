// Склейка режима клипа (session.svelte.ts): автомат + транспорт + плеер. Плеер и сервер подменены, плеер YouTube —
// записью отправленных команд; автомат и транспорт настоящие.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { api, type Track } from '../api'
import { player } from '../../player/player.svelte'
import { clips, splitKey } from './session.svelte'
import { YT_PAUSED, YT_PLAYING } from './yt-embed'

// Этот набор проверяет сохраненный режим, когда он включен в сборке.
vi.mock('./release-enabled.json', () => ({ default: true }))

const track = (ref: string): Track => ({ ref, title: 'Signals', artist: 'Foo', artists: [{ name: 'Foo' }] as Track['artists'], album: null,
  duration_ms: 200_000, cover_url: null, url: null, explicit: false, available: true })
const ID_A = 'clipAAAAAA1'
const ID_B = 'clipBBBBBB1'
const flush = () => new Promise(r => setTimeout(r, 0))
const clipFor = (id: string) => ({ id, title: 'Foo - Signals (Official Video)', channel: 'Synthetic label', duration_s: 205,
  category: '10', embeddable: true, syndicated: true })

let sent: [string, unknown[] | undefined][]
const funcs = () => sent.map(s => s[0])
let spies: ReturnType<typeof makeSpies>

function makeSpies() {
  return {
    pause: vi.spyOn(player, 'pause').mockImplementation(() => { player.playing = false }),
    play: vi.spyOn(player, 'play').mockImplementation(async () => { player.playing = true }),
    next: vi.spyOn(player, 'next').mockResolvedValue(undefined),
    prev: vi.spyOn(player, 'prev').mockResolvedValue(undefined),
    seek: vi.spyOn(player, 'seek').mockImplementation(() => {}),
    toggle: vi.spyOn(player, 'toggle').mockImplementation(() => {}),
  }
}

/** Видео стало источником: поиск → клип → плеер YouTube готов и играет, музыка поставлена на паузу. */
async function drive(ref = 'sc:101', id = ID_A) {
  vi.spyOn(api, 'clipSearch').mockResolvedValue({ items: [clipFor(id)] } as never)
  player.tracks = [track(ref)]
  player.order = [0]
  player.pos = 0
  player.playing = true
  clips.ctl.setVisible(true)
  clips.ctl.setTrack({ ref, title: 'Signals', artist: 'Foo', artists: ['Foo'], durationMs: 200_000 })
  clips.ctl.enable()
  await flush()
  expect(clips.view.kind).toBe('video')
  clips.ctl.videoReady(ref, id)
  const key = `${ref}|${id}`
  clips.video.onReady(key)
  expect(player.playing).toBe(true)
  expect(clips.driving).toBe(false)

  clips.video.onState(key, YT_PLAYING)
  clips.ctl.videoState(ref, id, YT_PLAYING)
  return key
}

beforeEach(() => {
  sent = []
  clips.connect((func, args) => { sent.push([func, args]) })
  spies = makeSpies()
})

afterEach(() => {
  clips.ctl.disable()
  clips.ctl.setVisible(false)
  clips.ctl.setTrack(null)
  clips.connect(null)
  player.playing = false
  vi.restoreAllMocks()
})

describe('splitKey', () => {
  it('ключ «ref|id» делится по последней черте', () => {
    expect(splitKey('sc:101|clipAAAAAA1')).toEqual(['sc:101', 'clipAAAAAA1'])
    expect(splitKey('yt:a|b|clipAAAAAA1')).toEqual(['yt:a|b', 'clipAAAAAA1'])
  })
})

describe('склейка: плеер YouTube привязан к ключу «ref|ролик»', () => {
  it('ролик показан — плеер привязан и источник; ушли из режима — отвязан, желание сброшено', async () => {
    const key = await drive()
    expect(clips.video.key).toBe(key)
    expect(clips.driving).toBe(true)
    expect(clips.videoPlaying).toBe(true)
    clips.toggle()
    expect(clips.videoWant).toBe(false)
    clips.ctl.disable()
    expect(clips.video.key).toBeNull()
    expect(clips.driving).toBe(false)
    expect(clips.videoWant).toBe(true)
    expect(clips.videoPlaying).toBe(false)
  })

  it('смена ролика = новый ключ: прошлая ручная пауза не переносится, события старого плеера отбрасываются', async () => {
    const keyA = await drive('sc:101', ID_A)
    clips.toggle()
    expect(clips.videoWant).toBe(false)
    clips.ctl.disable()
    const keyB = await drive('sc:102', ID_B)
    expect(keyB).not.toBe(keyA)
    expect(clips.video.key).toBe(keyB)
    expect(clips.videoWant).toBe(true)
    clips.video.onState(keyA, YT_PAUSED)
    expect(clips.videoPlaying).toBe(true)
  })
})

describe('склейка: handles()', () => {
  it('источник — не видео: ничего не забирает', () => {
    expect(clips.handles('toggle')).toBe(false)
    expect(clips.handles('play')).toBe(false)
    expect(clips.handles('prev')).toBe(false)
    expect(sent).toEqual([])
  })

  it('источник — видео: играть/пауза и перемотка идут в YouTube, остальное — мимо', async () => {
    await drive()
    sent.length = 0
    expect(clips.handles('toggle')).toBe(true)
    expect(funcs()).toEqual(['pauseVideo'])
    expect(clips.videoWant).toBe(false)
    // «пауза» при паузе и «играть» при игре ничего не шлют, но команду забирают: музыка не стартует
    expect(clips.handles('pause')).toBe(true)
    expect(funcs()).toEqual(['pauseVideo'])
    expect(clips.handles('play')).toBe(true)
    expect(funcs()).toEqual(['pauseVideo', 'playVideo'])
    expect(clips.handles('play')).toBe(true)
    expect(funcs()).toEqual(['pauseVideo', 'playVideo'])
    expect(clips.handles('seek_fwd')).toBe(true)
    expect(sent.at(-1)?.[0]).toBe('seekTo')
    expect(clips.handles('volume_up')).toBe(false)
    expect(clips.handles('like')).toBe(false)
    expect(spies.play).not.toHaveBeenCalled()
    expect(spies.toggle).not.toHaveBeenCalled()
  })

  it('горячие клавиши двигают время клипа на те же 5 секунд, что и аудио', async () => {
    await drive()
    vi.spyOn(clips.video, 'positionSec').mockReturnValue(30)
    vi.spyOn(clips.video, 'seek').mockImplementation(() => {})
    expect(clips.handles('seek_fwd')).toBe(true)
    expect(clips.video.seek).toHaveBeenLastCalledWith(35)
    expect(clips.handles('seek_back')).toBe(true)
    expect(clips.video.seek).toHaveBeenLastCalledWith(25)
    expect(spies.seek).not.toHaveBeenCalled()
  })

  it('медиаклавиши и пульт через player.command: пока видео — источник, трек не запускается', async () => {
    await drive()
    sent.length = 0
    player.playing = false
    await player.command('toggle')
    expect(funcs()).toEqual(['pauseVideo'])
    await player.command('play')
    expect(funcs()).toEqual(['pauseVideo', 'playVideo'])
    await player.command('pause')
    expect(funcs()).toEqual(['pauseVideo', 'playVideo', 'pauseVideo'])
    expect(spies.toggle).not.toHaveBeenCalled()
    expect(spies.play).not.toHaveBeenCalled()
  })

  it('видео не источник: player.command — обычное управление плеером', async () => {
    await player.command('toggle')
    await player.command('next')
    expect(spies.toggle).toHaveBeenCalledTimes(1)
    expect(spies.next).toHaveBeenCalledTimes(1)
  })
})

describe('склейка: «назад»', () => {
  it('дальше трёх секунд — в начало ролика, трек очереди не меняется', async () => {
    await drive()
    sent.length = 0
    clips.video.onTime(clips.video.key!, 20)
    clips.prev()
    expect(sent.at(-1)).toEqual(['seekTo', [0, true]])
    expect(spies.prev).not.toHaveBeenCalled()
    expect(spies.seek).not.toHaveBeenCalled()
  })

  it('с самого начала — музыка в ноль и предыдущий трек (иначе «назад» только перемотало бы паузу)', async () => {
    await drive()
    sent.length = 0
    clips.prev()
    expect(sent).toEqual([])
    expect(spies.seek).toHaveBeenCalledWith(0)
    expect(spies.prev).toHaveBeenCalledTimes(1)
    expect(spies.seek.mock.invocationCallOrder[0]).toBeLessThan(spies.prev.mock.invocationCallOrder[0])
  })
})

describe('склейка: ручная пауза не запускает музыку (P0)', () => {
  it('пауза кнопкой Sonar → play в YouTube → pause в YouTube → выход из клипа: музыка стоит', async () => {
    const key = await drive()
    expect(spies.pause).toHaveBeenCalledTimes(1)
    clips.toggle()
    clips.video.onState(key, YT_PAUSED)
    clips.video.onState(key, YT_PLAYING)
    expect(clips.videoWant).toBe(true)
    clips.video.onState(key, YT_PAUSED)
    expect(clips.videoWant).toBe(false)
    clips.ctl.disable()
    expect(spies.play).not.toHaveBeenCalled()
  })

  it('без ручной паузы выход из клипа возвращает музыку, которую остановил переход к видео', async () => {
    await drive()
    clips.ctl.disable()
    expect(spies.play).toHaveBeenCalledTimes(1)
  })
})

describe('медиапанель Windows в режиме клипа', () => {
  it('пока источник — видео, «играет» — состояние видео, а не музыки на паузе', async () => {
    const key = await drive()
    expect(player.playing).toBe(false)
    expect(player.mediaPlayingHook?.()).toBe(true)
    clips.video.onState(key, YT_PAUSED)
    expect(player.mediaPlayingHook?.()).toBe(false)
  })

  it('без клипа — своё состояние плеера', () => {
    expect(player.mediaPlayingHook?.()).toBeNull()
  })
})
