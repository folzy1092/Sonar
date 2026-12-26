// Проверяем фактическую скорость HTMLAudioElement на границе снятия удержания, без ложного выезда после неё.
import { afterEach, beforeEach, describe, expect, it, onTestFinished, vi } from 'vitest'
import { api, type Track } from '../lib/api'
import { settings } from '../lib/settings.svelte'
import { player } from './player.svelte'
import { tempo } from './tempo.svelte'
import { GLIDE_MS } from './rate-glide'
import type { BlendAnalysis } from './blend/analysis'
import { makeFixedTempoTarget } from './blend/fixed-tempo'

type Deck = HTMLAudioElement & { plays: number; pauses: number; rates: number[] }

/** Дек: только то, что трогает скорость. Каждая запись `playbackRate` — в журнал `rates`. */
function deck(rate = 1, paused = false): Deck {
  let r = rate
  const d = {
    paused,
    preservesPitch: true,
    defaultPlaybackRate: 1,
    plays: 0,
    pauses: 0,
    rates: [] as number[],
    src: '',
    get playbackRate() {
      return r
    },
    set playbackRate(v: number) {
      r = v
      d.rates.push(v)
    },
    play() {
      d.plays++
      d.paused = false
      return Promise.resolve()
    },
    pause() {
      d.pauses++
      d.paused = true
    },
  }
  return d as unknown as Deck
}

const track = (ref: string): Track => ({ ref, title: ref, artist: 'A', artists: [], album: null, duration_ms: 240_000,
  cover_url: null, url: null, explicit: false, available: true })
const analysis = (ref: string, bpm = 120) => ({ ref, bpm, bpmConf: 0.9, gridStable: true }) as BlendAnalysis

type Internals = {
  audio: HTMLAudioElement | null
  blendHost: { hold(on: boolean): void }
  applySpeed(glide?: boolean): void
  maybeCrossfade(a: HTMLAudioElement, ms: number): void
  glide: unknown
  ctx: AudioContext | null
  fixedTempo: unknown
  blendHeld: boolean
}
const p = player as unknown as Internals
const saved = { rate: tempo.rate, linked: tempo.linked, keep: tempo.keep }

/** Переход: дек A держит контроллер, B играет на временном коэффициенте, B стал текущим, удержание снято. */
function blendTo(b: Deck, k: number) {
  p.blendHost.hold(true)
  b.playbackRate = k
  b.rates.length = 0
  p.audio = b
  p.blendHost.hold(false)
}

function expectNoLaterWrites(d: Deck) {
  const count = d.rates.length
  vi.advanceTimersByTime(GLIDE_MS * 2)
  expect(d.rates).toHaveLength(count)
  expect(p.glide).toBeNull()
}

beforeEach(() => {
  vi.stubGlobal('window', globalThis)
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'performance', 'Date'] })
  tempo.rate = 1
  tempo.linked = true
  tempo.keep = true
  p.blendHeld = false
  p.glide = null
})

afterEach(() => {
  p.glide = null
  p.blendHeld = false
  p.audio = null
  p.ctx = null
  p.fixedTempo = null
  player.setRoomRate(null)
  player.context = ''
  tempo.rate = saved.rate
  tempo.linked = saved.linked
  tempo.keep = saved.keep
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('ПК: скорость после сведения возвращается к цели и не наследуется', () => {
  it.each([1.05, 0.97, 0.93])('на границе сведения %f уже 1×, меню скорости не трогается', (k) => {
    const b = deck()
    blendTo(b, k)
    expect(b.playbackRate).toBe(1)
    expectNoLaterWrites(b)
    expect(tempo.rate).toBe(1)
    expect(p.glide).toBeNull()
  })

  it('пользовательская скорость 2× применяется на границе, а не после неё', () => {
    tempo.rate = 2
    const b = deck()
    blendTo(b, 1.94)
    expect(b.playbackRate).toBe(2)
    expect(tempo.rate).toBe(2)
    expectNoLaterWrites(b)
  })

  it('«В темпе трека»: сохраняется пользовательская скорость', () => {
    p.ctx = {} as AudioContext
    player.tracks = [track('sc:a'), track('sc:b')]
    player.order = [0, 1]
    player.pos = 1
    player.context = 'tempo:t'
    player.blendAnalysisOf = (ref) => (ref === 'sc:b' ? analysis(ref, 125) : analysis(ref, 120))
    p.fixedTempo = { scope: 'tempo:t', target: makeFixedTempoTarget(analysis('sc:a', 120), 1)! }
    const b = deck()
    blendTo(b, 1.05)
    expect(b.playbackRate).toBe(1)
    expectNoLaterWrites(b)
    expect(tempo.rate).toBe(1)
  })

  it('в комнате на границе действует скорость ведущего, не 2× из меню', () => {
    player.context = 'room:fixture'
    player.setRoomRate(1.02)
    tempo.rate = 2
    const b = deck()
    blendTo(b, 0.97)
    expect(b.playbackRate).toBe(1.02)
    expect(tempo.rate).toBe(2)
    expectNoLaterWrites(b)
  })

  it('цепочка A→B→C: план B→C считается от скорости из меню, а не от коэффициента перехода A→B', () => {
    p.ctx = {} as AudioContext
    player.tracks = [track('sc:a'), track('sc:b'), track('sc:c')]
    player.order = [0, 1, 2]
    player.pos = 1
    player.context = 'likes'
    player.playing = true
    player.loading = false
    vi.spyOn(settings, 'get').mockImplementation((key) => (key === 'audio.blend' ? true : (false as never)))
    const consider = vi.spyOn(player.blend, 'consider').mockReturnValue(true)
    const b = deck()
    ;(b as unknown as { duration: number }).duration = 240
    const chains = (player as unknown as { chains: Map<HTMLAudioElement, unknown> }).chains
    chains.set(b, { setUserPitch: () => {} })
    onTestFinished(() => void chains.delete(b))
    blendTo(b, 1.05)
    expect(b.playbackRate).toBe(1)
    p.maybeCrossfade(b, 200_000)
    expect(consider).toHaveBeenCalled()
    expect(consider.mock.calls[0][0]).toMatchObject({ rateA: 1, linkedA: true })
    expectNoLaterWrites(b)
    // B→C: тот же механизм, C тоже возвращается к 1×
    player.pos = 2
    const c = deck()
    blendTo(c, 0.93)
    expect(c.playbackRate).toBe(1)
    expectNoLaterWrites(c)
    expect(tempo.rate).toBe(1)
  })

  it('пауза после сведения: звук не возобновляется', () => {
    vi.spyOn(player.blend, 'pause').mockImplementation(() => {})
    const b = deck()
    blendTo(b, 1.05)
    player.pause()
    expect(b.playbackRate).toBe(1)
    expect(b.paused).toBe(true)
    expect(b.plays).toBe(0)
    const after = b.rates.length
    expectNoLaterWrites(b)
    expect(b.rates.length).toBe(after)
  })

  it('переход закончился на паузе: цель сразу, без выезда и без play()', () => {
    const b = deck(1, true)
    blendTo(b, 0.97)
    expect(b.playbackRate).toBe(1)
    expect(b.rates).toEqual([1])
    expect(b.plays).toBe(0)
  })

  it('перемотка после сведения: позиция только та, что просили', () => {
    vi.spyOn(player.blend, 'cancel').mockImplementation(() => {})
    const b = deck()
    ;(b as unknown as { src: string }).src = 'x'
    blendTo(b, 0.93)
    player.seek(30_000)
    expect(b.playbackRate).toBe(1)
    expect((b as unknown as { currentTime: number }).currentTime).toBe(30)
    const after = b.rates.length
    expectNoLaterWrites(b)
    expect(b.rates.length).toBe(after)
  })

  it('ручная смена во время перехода: меню не пишет в дек, на границе применяет последнюю цель', () => {
    const b = deck()
    p.blendHost.hold(true)
    b.playbackRate = 0.97
    p.audio = b
    b.rates.length = 0
    tempo.rate = 1.1
    p.applySpeed()
    expect(b.rates).toEqual([])
    p.blendHost.hold(false)
    expect(b.playbackRate).toBe(1.1)
    expectNoLaterWrites(b)
  })

  it('следующий переход не получает отложенных записей скорости предыдущего', () => {
    const b = deck()
    blendTo(b, 1.05)
    p.blendHost.hold(true)
    expect(b.playbackRate).toBe(1)
    expect(p.glide).toBeNull()
    const after = b.rates.length
    expectNoLaterWrites(b)
    expect(b.rates.length).toBe(after)
  })

  it('отмена перехода до передачи дека: A остаётся на своей скорости, цель/коэффициент B к нему не применяются', () => {
    tempo.rate = 1.15
    const a = deck(1.15)
    p.audio = a
    p.blendHost.hold(true)
    const b = deck(1.05)
    a.rates.length = 0
    p.blendHost.hold(false)
    expectNoLaterWrites(a)
    expect(a.playbackRate).toBe(1.15)
    expect(a.rates).toEqual([])
    expect(b.rates).toEqual([])
  })

  it('системные метаданные получают реальную скорость дека', () => {
    const update = vi.spyOn(api, 'mediaUpdate').mockResolvedValue(undefined as never)
    player.tracks = [track('sc:b')]
    player.order = [0]
    player.pos = 0
    const b = deck()
    blendTo(b, 1.05)
    expectNoLaterWrites(b)
    ;(player as unknown as { updateMedia(): void }).updateMedia()
    expect(update.mock.calls.at(-1)?.[0]).toMatchObject({ rate: 1 })
  })
})

describe('ПК: «В темпе трека» в сведении', () => {
  it('по окончании сведения стартовая скорость сида равна цели', async () => {
    player.tracks = [track('sc:b')]
    player.order = [0]
    player.pos = 0
    const b = deck()
    blendTo(b, 1.05)
    expect(b.playbackRate).toBe(1)
    expectNoLaterWrites(b)
    expect(player.speedTarget).toBe(1)
  })

  it('между передачей дека и концом удержания (выезд ещё не начат) — цель, а не коэффициент дека', async () => {
    player.tracks = [track('sc:b')]
    player.order = [0]
    player.pos = 0
    tempo.rate = 1.2
    const b = deck()
    p.blendHost.hold(true)
    b.playbackRate = 1.05 * 1.2
    p.audio = b
    expect(p.glide).toBeNull()
    expect(player.speedTarget).toBe(1.2)
    p.blendHost.hold(false)
  })

  it('то же при «В темпе трека»: сохраняется пользовательская скорость', async () => {
    p.ctx = {} as AudioContext
    player.tracks = [track('sc:b')]
    player.order = [0]
    player.pos = 0
    player.context = 'tempo:t'
    player.blendAnalysisOf = () => analysis('sc:b', 125)
    p.fixedTempo = { scope: 'tempo:t', target: makeFixedTempoTarget(analysis('sc:a', 120), 1)! }
    const b = deck()
    p.blendHost.hold(true)
    b.playbackRate = 1.05
    p.audio = b
    expect(player.speedTarget).toBe(1)
    p.blendHost.hold(false)
  })
})

it.each([1, 1.2])('десять переходов подбора сохраняют личную скорость %s×', rate => {
  tempo.rate = rate
  player.context = 'tempo:ten'
  const bpms = [145, 151, 155, 152, 149, 143, 148, 147, 151, 144, 150]
  player.tracks = bpms.map((_, index) => track(String(index)))
  player.order = bpms.map((_, index) => index)
  player.blendAnalysisOf = ref => analysis(ref, bpms[Number(ref)])
  p.fixedTempo = { scope: player.context, target: makeFixedTempoTarget(analysis('0', 145), 1) }
  for (let pos = 1; pos < bpms.length; pos++) {
    player.pos = pos
    const next = deck()
    blendTo(next, rate * 1.035)
    expect(next.playbackRate).toBe(rate)
    expect(player.fixedTempoPlaying).toBe(145)
    expectNoLaterWrites(next)
  }
})
