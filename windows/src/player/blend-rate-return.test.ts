// Скорость после сведения (P0, docs/SONAR_PARALLEL_PLAYER_MIX_DEEP.md «C и D»): временный коэффициент перехода
// (1.05 / 0.97 / 0.93) живёт только в деке, а после передачи дека плавно уходит к цели — скорости из меню, «В темпе
// трека» или 1×. В меню скорости, настройки и план следующего перехода он не попадает. Сверено с Android
// (`BlendRateReturn.kt`); на ПК механизм свой — выезд `rate-glide.ts` по таймеру.
import { afterEach, beforeEach, describe, expect, it, onTestFinished, vi } from 'vitest'
import { api, type Track } from '../lib/api'
import { settings } from '../lib/settings.svelte'
import { player } from './player.svelte'
import { tempo } from './tempo.svelte'
import { GLIDE_MS, GLIDE_STEP_MS } from './rate-glide'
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

/** Прогнать выезд до конца; вернуть, как ехала скорость. */
function runGlide(d: Deck): number[] {
  vi.advanceTimersByTime(GLIDE_MS + GLIDE_STEP_MS * 3)
  return d.rates.slice()
}

function expectSmooth(rates: number[], from: number, to: number) {
  expect(rates.length).toBeGreaterThan(10)
  expect(rates[rates.length - 1]).toBe(to)
  let prev = from
  for (const r of rates) {
    // ни одного прыжка: шаг 40 мс ease-out за 1,5 с — не больше 8 % разницы на шаг (крутизна в начале 3·40/1500)
    expect(Math.abs(r - prev)).toBeLessThanOrEqual(Math.abs(to - from) * 0.081)
    // монотонно к цели
    expect(Math.sign(to - from) * (r - prev)).toBeGreaterThanOrEqual(-1e-12)
    prev = r
  }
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
  tempo.rate = saved.rate
  tempo.linked = saved.linked
  tempo.keep = saved.keep
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('ПК: скорость после сведения возвращается к цели и не наследуется', () => {
  it.each([1.05, 0.97, 0.93])('коэффициент %f → плавно к 1×, меню скорости не трогается', (k) => {
    const b = deck()
    blendTo(b, k)
    expectSmooth(runGlide(b), k, 1)
    expect(b.playbackRate).toBe(1)
    expect(tempo.rate).toBe(1)
    expect(p.glide).toBeNull()
  })

  it('своя скорость пользователя 1.2 — цель она, а не 1× и не коэффициент', () => {
    tempo.rate = 1.2
    const b = deck()
    blendTo(b, 1.05 * 1.2)
    expectSmooth(runGlide(b), 1.26, 1.2)
    expect(tempo.rate).toBe(1.2)
  })

  it('«В темпе трека»: цель — скорость трека под общий BPM', () => {
    p.ctx = {} as AudioContext
    player.tracks = [track('sc:a'), track('sc:b')]
    player.order = [0, 1]
    player.pos = 1
    player.context = 'tempo:t'
    player.blendAnalysisOf = (ref) => (ref === 'sc:b' ? analysis(ref, 125) : analysis(ref, 120))
    p.fixedTempo = { scope: 'tempo:t', target: makeFixedTempoTarget(analysis('sc:a', 120), 1)! }
    const b = deck()
    blendTo(b, 1.05)
    const rates = runGlide(b)
    // 120 / 125 = 0.96: туда и едет; меню скорости — по-прежнему 1×
    expect(rates[rates.length - 1]).toBeCloseTo(0.96, 9)
    expect(tempo.rate).toBe(1)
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
    // выезд ещё идёт (дек на ~1.04), а план следующего перехода уже от 1×
    vi.advanceTimersByTime(GLIDE_STEP_MS)
    expect(b.playbackRate).toBeGreaterThan(1.01)
    p.maybeCrossfade(b, 200_000)
    expect(consider).toHaveBeenCalled()
    expect(consider.mock.calls[0][0]).toMatchObject({ rateA: 1, linkedA: true })
    runGlide(b)
    // B→C: тот же механизм, C тоже возвращается к 1×
    player.pos = 2
    const c = deck()
    blendTo(c, 0.93)
    expectSmooth(runGlide(c), 0.93, 1)
    expect(tempo.rate).toBe(1)
  })

  it('пауза во время возврата: сразу цель, звук не возобновляется', () => {
    vi.spyOn(player.blend, 'pause').mockImplementation(() => {})
    const b = deck()
    blendTo(b, 1.05)
    vi.advanceTimersByTime(GLIDE_STEP_MS * 3)
    player.pause()
    expect(b.playbackRate).toBe(1)
    expect(b.paused).toBe(true)
    expect(b.plays).toBe(0)
    const after = b.rates.length
    runGlide(b)
    expect(b.rates.length).toBe(after)
  })

  it('переход закончился на паузе: цель сразу, без выезда и без play()', () => {
    const b = deck(1, true)
    blendTo(b, 0.97)
    expect(b.playbackRate).toBe(1)
    expect(b.rates).toEqual([1])
    expect(b.plays).toBe(0)
  })

  it('перемотка во время возврата: сразу цель, позиция — только та, что просили', () => {
    vi.spyOn(player.blend, 'cancel').mockImplementation(() => {})
    const b = deck()
    ;(b as unknown as { src: string }).src = 'x'
    blendTo(b, 0.93)
    vi.advanceTimersByTime(GLIDE_STEP_MS * 2)
    player.seek(30_000)
    expect(b.playbackRate).toBe(1)
    expect((b as unknown as { currentTime: number }).currentTime).toBe(30)
    const after = b.rates.length
    runGlide(b)
    expect(b.rates.length).toBe(after)
  })

  it('ручная смена скорости во время возврата: дек едет к новому выбору, коэффициент забыт', () => {
    const b = deck()
    blendTo(b, 1.05)
    vi.advanceTimersByTime(GLIDE_STEP_MS * 5)
    tempo.rate = 1.3
    p.applySpeed()
    const rates = runGlide(b)
    expect(rates[rates.length - 1]).toBe(1.3)
    expect(tempo.rate).toBe(1.3)
  })

  it('ручная смена во время перехода: меню не пишет в дек, после передачи — плавно к выбору', () => {
    const b = deck()
    p.blendHost.hold(true)
    b.playbackRate = 0.97
    p.audio = b
    b.rates.length = 0
    tempo.rate = 1.1
    p.applySpeed()
    expect(b.rates).toEqual([])
    p.blendHost.hold(false)
    expectSmooth(runGlide(b), 0.97, 1.1)
  })

  it('следующий переход начался до конца возврата: возврат дописан к цели, дальше скоростью правит сведение', () => {
    const b = deck()
    blendTo(b, 1.05)
    vi.advanceTimersByTime(GLIDE_STEP_MS * 2)
    p.blendHost.hold(true)
    expect(b.playbackRate).toBe(1)
    expect(p.glide).toBeNull()
    const after = b.rates.length
    runGlide(b)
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
    runGlide(a)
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
    runGlide(b)
    ;(player as unknown as { updateMedia(): void }).updateMedia()
    expect(update.mock.calls.at(-1)?.[0]).toMatchObject({ rate: 1 })
  })
})

describe('ПК: «В темпе трека» во время возврата скорости', () => {
  it('стартовая скорость сида — цель возврата, а не временный коэффициент перехода', async () => {
    player.tracks = [track('sc:b')]
    player.order = [0]
    player.pos = 0
    const b = deck()
    blendTo(b, 1.05)
    vi.advanceTimersByTime(GLIDE_STEP_MS)
    expect(b.playbackRate).toBeGreaterThan(1.01)
    expect(await player.fixedTempoSeedRate('sc:b')).toBe(1)
    runGlide(b)
    expect(await player.fixedTempoSeedRate('sc:b')).toBe(1)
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
    expect(await player.fixedTempoSeedRate('sc:b')).toBe(1.2)
    p.blendHost.hold(false)
  })

  it('то же при «В темпе трека»: цель — скорость трека под общий BPM', async () => {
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
    expect(await player.fixedTempoSeedRate('sc:b')).toBeCloseTo(0.96, 9)
    p.blendHost.hold(false)
  })
})
