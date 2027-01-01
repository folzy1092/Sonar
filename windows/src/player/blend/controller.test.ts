// Контроллер сведения (docs/BLEND.md §6, §14) на поддельных деках: преролл и тихий старт B, A текущий до
// промоута, промоут без `load()`, пауза, перемотка, «Следующий», ошибка B, откат при поздней загрузке,
// фаза сходится, выключение не рвёт идущий переход.

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { BlendAnalysis } from './analysis'
import type { ChainLike } from './automation'
import {
  BLEND_DEFAULTS,
  type BlendDeck,
  BlendController,
  type OwnSound,
  type BlendEventInfo,
  type BlendSettings,
  type BlendVocalSnapshot,
  type MediaLike,
  expectedB,
} from './controller.svelte'
import { curvesFor } from './curves'
import { makeFixedTempoTarget, type FixedTempoTarget } from './fixed-tempo'
import { BEATS_PER_BAR, type Phrase } from './structure'

const STEP = 0.05
const NYQUIST = 24_000

/** `AudioParam` с таймлайном: что реально звучит в момент t. */
class TimelineParam {
  private events: { t: number; v: number; ramp: boolean }[] = []
  constructor(
    private readonly clock: () => number,
    private readonly initial: number,
  ) {}
  get value() {
    return this.at(this.clock())
  }
  cancelScheduledValues(t: number) {
    this.events = this.events.filter((e) => e.t < t)
  }
  setValueAtTime(v: number, t: number) {
    this.events.push({ t, v, ramp: false })
  }
  linearRampToValueAtTime(v: number, t: number) {
    this.events.push({ t, v, ramp: true })
  }
  at(t: number): number {
    let v = this.initial
    let prevT = 0
    for (const e of this.events) {
      if (e.t <= t) {
        v = e.v
        prevT = e.t
        continue
      }
      return e.ramp ? v + ((e.v - v) * (t - prevT)) / (e.t - prevT) : v
    }
    return v
  }
}

class FakeMedia implements MediaLike {
  currentTime = 0
  seeking = false
  readyState = 4
  /** Каждая запись скорости — в журнал теста (прыжки слышимого дека). */
  rateWrites: { from: number; to: number }[] = []
  private rate = 1
  get playbackRate() {
    return this.rate
  }
  set playbackRate(v: number) {
    this.rateWrites.push({ from: this.rate, to: v })
    this.rate = v
  }
  preservesPitch = true
  paused = true
  play() {
    this.paused = false
    return Promise.resolve()
  }
  pause() {
    this.paused = true
  }
}

interface Deck extends BlendDeck {
  el: FakeMedia
  gain: TimelineParam
  shift: number
}

const PHRASES: Phrase[] = [
  { bar: 0, kind: 'intro' },
  { bar: 16, kind: 'body' },
  { bar: 32, kind: 'drop' },
  { bar: 48, kind: 'outro' },
] as Phrase[]

function track(ref: string, bpm = 128, nBars = 64): BlendAnalysis {
  const beatMs = 60000 / bpm
  const endMs = nBars * BEATS_PER_BAR * beatMs
  const fill = (x: number) => Array.from({ length: nBars }, () => x)
  return {
    version: 1,
    ref,
    durationMs: endMs + 2000,
    startMs: 0,
    endMs,
    bpm,
    bpmConf: 0.9,
    beatMs,
    firstBeatMs: 0,
    downbeat: 0,
    gridStable: true,
    key: 0,
    keyConf: 0.8,
    loudness: -10,
    bars: { energy: fill(0.5), low: fill(0.5), mid: fill(0.3), onsets: fill(0.5) },
    phrases: PHRASES,
  } as unknown as BlendAnalysis
}

interface Track {
  ref: string
}

interface Setup {
  feedback?: () => Promise<import('./pair-feedback').PairBinding | undefined>
  feedbackRevision?: () => string
  settings?: Partial<BlendSettings>
  tempoTarget?: FixedTempoTarget
  rateA?: number
  loadDelaySec?: number
  extentB?: ReturnType<NonNullable<BlendDeck['extent']>>
  bpmA?: number
  bpmB?: number
  /** Громкость B, LUFS (у A −10): разница даёт поправку громкости B. */
  loudB?: number
  /** Тональность B (у A — 0): другая даёт сдвиг тона, который снимается после перехода. */
  keyB?: number
  /** Свой звук B («Для этого трека»). */
  soundB?: { rate: number; pitch: number; linked: boolean }
  readSound?: () => Promise<OwnSound>
}

interface Ev {
  name: string
  extra: string
  info?: BlendEventInfo<{ ref: string }, Deck>
  /** Сколько раз к этому событию записали скорость B. */
  bWrites: number
}

function setup(over: Setup = {}) {
  let now = 0
  const clock = () => now
  const decks: Deck[] = []
  const makeDeck = (): Deck => {
    const p = (v: number) => new TimelineParam(clock, v) as unknown as AudioParam
    const gain = new TimelineParam(clock, 1)
    const deck = { el: new FakeMedia(), gain, shift: 1 } as Deck
    deck.chain = {
      gain: { gain: gain as unknown as AudioParam },
      bands: { low: { gain: p(0) }, mid: { gain: p(0) }, high: { gain: p(0) } },
      hp: { frequency: p(10), Q: p(Math.SQRT1_2) },
      lp: { frequency: p(NYQUIST) },
      echoSend: { gain: p(0) },
      feedback: { gain: p(0) },
      delay: { delayTime: p(0) },
      setUserPitch: async () => {},
      setShift: async (r: number) => {
        deck.shift = r
      },
    } satisfies ChainLike
    decks.push(deck)
    return deck
  }
  const analyses = new Map([
    ['a', track('a', over.bpmA ?? 128)],
    ['b', { ...track('b', over.bpmB ?? 128), loudness: over.loudB ?? -10, key: over.keyB ?? 0 }],
  ])
  const log = {
    promoted: [] as { deck: Deck; listenedMs: number }[],
    released: [] as Deck[],
    held: [] as boolean[],
    releaseRates: [] as number[],
    loads: 0,
    events: [] as Ev[],
  }
  let vocal: BlendVocalSnapshot | undefined
  let requestedRate: number | undefined
  const ctl = new BlendController<Track, Deck>({
    now: clock,
    nyquist: NYQUIST,
    feedback: over.feedback,
    feedbackRevision: over.feedbackRevision,
    settings: () => ({ ...BLEND_DEFAULTS, type: 'bass', ...over.settings }),
    analysis: (ref) => analyses.get(ref) ?? null,
    vocals: (ref) => ref === 'a' ? vocal : undefined,
    sound: over.readSound ?? (async () => over.soundB ?? { rate: 1, pitch: 0, linked: false }),
    load: (_t, startSec) => {
      log.loads++
      const deck = makeDeck()
      deck.gain.setValueAtTime(0, now)
      deck.el.currentTime = startSec
      if (over.extentB) deck.extent = () => over.extentB!
      if (!over.loadDelaySec) return Promise.resolve(deck)
      return new Promise<Deck>((r) => setTimeout(() => r(deck), over.loadDelaySec! * 1000))
    },
    promote: (deck, listenedMs) => log.promoted.push({ deck, listenedMs }),
    release: (deck, onStep) => {
      deck.el.pause()
      onStep?.('stopped', 1)
      log.released.push(deck)
      onStep?.('released', 2)
    },
    targetRate: () => requestedRate,
    hold: (on) => {
      log.held.push(on)
      if (!on && log.promoted.length) log.releaseRates.push(log.promoted.at(-1)!.deck.el.playbackRate)
    },
    event: (name, extra, info) => log.events.push({ name, extra, info, bWrites: info?.deckB?.el.rateWrites.length ?? 0 }),
    disabledRemotely: () => remotelyOff,
  })
  const deckA = makeDeck()
  deckA.el.paused = false
  if (over.rateA !== undefined) deckA.el.playbackRate = over.rateA
  let durMs = analyses.get('a')!.durationMs
  const frozen = new Set<Deck>()
  let enabled = true
  let remotelyOff = false
  let nextRef = 'b'
  let manualScope = 'owner:load:entry-a:entry-b'
  let manualGeneration = 0
  let current: Deck = deckA

  const consider = () => {
    const scope = manualScope
    return ctl.consider({
      a: { ref: 'a' },
      b: { ref: nextRef },
      deckA,
      posMs: deckA.el.currentTime * 1000,
      durMs,
      enabled,
      rateA: over.rateA ?? 1,
      linkedA: false,
      tempoTarget: over.tempoTarget,
      manualScope: scope,
      manualGeneration,
      manualCurrent: () => scope === manualScope ? manualGeneration : null,
    })
  }

  /** Как плеер: шаг времени, `timeupdate` → `consider`, пока A текущий; потом таймеры контроллера. */
  async function advance(sec: number) {
    for (let i = 0; i < Math.round(sec / STEP); i++) {
      now += STEP
      for (const d of decks) if (!d.el.paused && !frozen.has(d)) d.el.currentTime += STEP * d.el.playbackRate
      if (current === deckA) consider()
      await vi.advanceTimersByTimeAsync(STEP * 1000)
      const last = log.promoted.at(-1)
      if (last) current = last.deck
    }
  }

  async function until(done: () => boolean, maxSec = 60) {
    for (let t = 0; !done(); t += STEP) {
      if (t > maxSec) throw new Error('не дождались')
      await advance(STEP)
    }
  }

  /** Встать на середину A, дождаться плана и промотать A к самому прероллу. */
  async function toPreroll() {
    deckA.el.currentTime = 60
    await advance(STEP)
    expect(ctl.phase).toBe('planned')
    while (ctl.phase === 'planned') {
      deckA.el.currentTime += 0.5
      await advance(STEP)
    }
    expect(ctl.phase).toBe('prerolling')
  }

  const deckB = () => decks[1] as Deck | undefined
  const bUnpaused = () => !!deckB() && !deckB()!.el.paused
  const bPlaying = () => bUnpaused() && log.events.some((e) => e.name === 'TRANSITION_SECOND_DECK_STARTED')

  return { setTargetRate: (rate: number) => { requestedRate = rate },
    ctl,
    deckA,
    deckB,
    bPlaying,
    bUnpaused,
    log,
    advance,
    until,
    toPreroll,
    consider,
    clock,
    analysis: (ref: string) => analyses.get(ref)!,
    setDuration: (ms: number) => { durMs = ms },
    replaceAnalysis: (a: BlendAnalysis) => analyses.set(a.ref, a),
    /** Время файла дека встало (`waiting` на ровном месте) — для `DECK_STALL`. */
    freeze: (d: Deck, on: boolean) => (on ? frozen.add(d) : frozen.delete(d)),
    setEnabled: (v: boolean) => (enabled = v),
    /** Как `remoteFlags.off('blend')` у хоста плеера. */
    setRemotelyOff: (v: boolean) => (remotelyOff = v),
    upgrade: (ref: string) => { const a = analyses.get(ref)!; analyses.set(ref, { ...a, version: a.version + 1 }) },
    setNext: (ref: string) => (nextRef = ref),
    setManualScope: (scope: string) => { manualScope = scope },
    setManualGeneration: (generation: number) => { manualGeneration = generation },
    setVocal: (v: BlendVocalSnapshot | undefined) => { vocal = v },
  }
}

beforeEach(() => vi.useFakeTimers())
afterEach(() => vi.useRealTimers())

describe('Будущий план (кнопки сведения)', () => {
  const scope = 'owner:load:entry-a:entry-b'

  async function planned() {
    const s = setup({ settings: { type: 'auto' } })
    s.deckA.el.currentTime = 30
    await s.advance(STEP)
    expect(s.ctl.phase).toBe('planned')
    expect(s.ctl.next?.manualScope).toBe(scope)
    return s
  }

  it('выбирает иной настоящий момент без перемотки, загрузки, смены скорости и записи в старый snapshot', async () => {
    const s = await planned(), old = s.ctl.next!
    const at = s.deckA.el.currentTime
    expect(old.total).toBeGreaterThan(1)
    expect(old.rank).toBeGreaterThan(0)
    expect(old.durationMs).toBeGreaterThan(0)
    expect(s.ctl.canAnother(old, scope)).toBe(true)
    expect(s.ctl.another(old, scope)).toBe(true)
    expect(s.ctl.next?.plan).not.toEqual(old.plan)
    expect(s.ctl.next?.rank).not.toBe(old.rank)
    expect(s.deckA.el.currentTime).toBe(at)
    expect(s.deckA.el.rateWrites).toHaveLength(0)
    expect(s.log.loads).toBe(0)
    expect(s.log.released).toHaveLength(0)
    expect(s.log.held).toHaveLength(0)
    expect(s.ctl.another(old, scope)).toBe(false)
    expect(s.ctl.previewAtMs(old, scope)).toBeNull()
  })

  it('после кнопки перемотки сохраняет выбранную точку только для того же владельца, дека и пары', async () => {
    const s = await planned()
    expect(s.ctl.another(s.ctl.next!, scope)).toBe(true)
    const expected = s.ctl.next!
    const ms = s.ctl.previewAtMs(expected, scope)
    expect(ms).toBe(expected.bStartAMs - 8000)
    expect(s.ctl.cancelForPreview(expected, scope, 1)).toBe(true)
    expect(s.ctl.next).toBeNull()
    s.setManualGeneration(1)
    s.deckA.el.currentTime = ms! / 1000
    s.consider()
    await vi.advanceTimersByTimeAsync(0)
    expect(s.ctl.next?.plan).toEqual(expected.plan)
    expect(s.log.loads).toBe(0)
  })

  it('одинаковые ref в другой позиции, новая загрузка/владелец и устаревшие ревизии не разрешают команду', async () => {
    const s = await planned(), expected = s.ctl.next!
    s.setManualScope('another-owner:load:entry-a:another-entry-b')
    expect(s.ctl.another(expected, scope)).toBe(false)
    expect(s.ctl.previewAtMs(expected, scope)).toBeNull()
    s.setManualScope(scope)
    s.upgrade('b')
    expect(s.ctl.another(expected, scope)).toBe(false)
    expect(s.ctl.previewAtMs(expected, scope)).toBeNull()
    expect(s.log.loads).toBe(0)
  })

  it('не редактирует план на границе преролла, во время паузы, seek или при запрете функции', async () => {
    const s = await planned(), expected = s.ctl.next!
    const untilPreroll = s.ctl.previewAtMs(expected, scope)!
    s.deckA.el.pause()
    expect(s.ctl.another(expected, scope)).toBe(false)
    expect(s.ctl.previewAtMs(expected, scope)).toBeNull()
    await s.deckA.el.play()
    s.deckA.el.seeking = true
    expect(s.ctl.another(expected, scope)).toBe(false)
    s.deckA.el.seeking = false
    s.setRemotelyOff(true)
    expect(s.ctl.previewAtMs(expected, scope)).toBeNull()
    s.setRemotelyOff(false)
    s.deckA.el.currentTime = untilPreroll / 1000
    expect(s.ctl.another(expected, scope)).toBe(false)
    expect(s.ctl.previewAtMs(expected, scope)).toBeNull()
    expect(s.log.loads).toBe(0)
  })

  it('не закрепляет ручной момент, если анализ обновился во время подготовки после seek', async () => {
    const s = await planned(), auto = s.ctl.next!.plan
    expect(s.ctl.another(s.ctl.next!, scope)).toBe(true)
    const expected = s.ctl.next!
    expect(s.ctl.cancelForPreview(expected, scope, 1)).toBe(true)
    s.setManualGeneration(1)
    s.consider()
    s.upgrade('b')
    await vi.advanceTimersByTimeAsync(0)
    expect(s.ctl.next?.plan).toEqual(auto)
  })

  it('не переносит старую выбранную точку в следующее пользовательское действие', async () => {
    const s = await planned(), auto = s.ctl.next!.plan
    expect(s.ctl.another(s.ctl.next!, scope)).toBe(true)
    const expected = s.ctl.next!
    expect(s.ctl.cancelForPreview(expected, scope, 1)).toBe(true)
    s.setManualGeneration(2)
    s.consider()
    await vi.advanceTimersByTimeAsync(0)
    expect(s.ctl.next?.plan).toEqual(auto)
    expect(s.ctl.previewAtMs(expected, scope)).toBeNull()
  })
})

describe('BlendController', () => {
  it('без анализа, на коротком треке, без B и с выключенным сведением — не берётся', () => {
    const s = setup()
    const base = {
      a: { ref: 'a' },
      b: { ref: 'b' },
      deckA: s.deckA,
      posMs: 0,
      durMs: 200_000,
      enabled: true,
      rateA: 1,
      linkedA: false,
    }
    expect(s.ctl.consider({ ...base, a: { ref: 'x' } })).toBe(false)
    expect(s.ctl.consider({ ...base, durMs: 30_000 })).toBe(false)
    expect(s.ctl.consider({ ...base, enabled: false })).toBe(false)
    expect(s.ctl.consider({ ...base, b: null })).toBe(false)
    expect(s.ctl.phase).toBe('idle')
  })

  it('преролл, B стартует молча, A текущий до конца, промоут без load(), потом всё в покое', async () => {
    const s = setup()
    await s.toPreroll()
    expect(s.log.held).toEqual([true])
    expect(s.log.loads).toBe(1)
    const plan = s.ctl.current!.plan
    expect(plan.kind).toBe('bass')
    let maxEarlyGain = 0
    await s.until(() => {
      const b = s.deckB()!
      if (s.bPlaying() && s.deckA.el.currentTime * 1000 < plan.outMs)
        maxEarlyGain = Math.max(maxEarlyGain, b.gain.at(s.clock()))
      return s.log.promoted.length > 0
    })
    // до начала перехода B уже играет (синк сходится), но не слышен
    expect(maxEarlyGain).toBeLessThan(0.05)
    expect(s.log.loads).toBe(1)
    const { deck, listenedMs } = s.log.promoted[0]
    expect(deck).toBe(s.deckB())
    expect(listenedMs).toBeGreaterThan(1000)
    // доведённый переход просят оценить
    expect(s.ctl.done?.kind).toBe(plan.kind)
    expect(s.ctl.done?.stat).not.toHaveProperty('choice')
    expect(s.ctl.done?.to).toBe(s.ctl.current?.to)
    // сведения для суточной сводки: вид, длина, «бит в бит», темп и тон A/B, сдвиг тона — без названий и ref
    const stat = s.ctl.done!.stat
    expect(stat.kind).toBe(plan.kind)
    expect(stat.beatmatch).toBe(plan.sync)
    expect(stat.lenSec).toBeCloseTo((plan.bars * 240) / plan.tempoA, 5)
    expect(stat.shift).toBe(plan.shift)
    expect(stat.bpmA).toBeGreaterThan(0)
    expect(stat.bpmB).toBeGreaterThan(0)
    expect(Object.keys(stat).sort()).toEqual(['beatmatch', 'bpmA', 'bpmB', 'keyA', 'keyB', 'kind', 'lenSec', 'shift'])
    expect(s.deckA.el.currentTime * 1000).toBeGreaterThanOrEqual(plan.endAMs - 60)
    await s.advance(1)
    expect(s.log.released).toContain(s.deckA)
    expect(s.deckA.el.paused).toBe(true)
    await s.advance(1)
    expect(s.ctl.phase).toBe('idle')
    expect(s.log.held).toEqual([true, false])
    expect(s.bPlaying()).toBe(true)
    expect(s.deckB()!.el.playbackRate).toBe(1)
    expect(s.deckB()!.gain.at(s.clock() + 5)).toBeCloseTo(1, 6)
    expect(s.deckB()!.shift).toBe(1)
  })

  it('фаза B сходится к сетке A после сдвига на 30 мс', async () => {
    const s = setup({ bpmB: 126 })
    await s.toPreroll()
    await s.until(s.bPlaying)
    await s.advance(0.5)
    s.deckB()!.el.currentTime += 0.03
    await s.advance(STEP)
    expect(s.ctl.phaseErrMs).toBeGreaterThan(20)
    await s.advance(3)
    expect(s.log.promoted).toHaveLength(0)
    expect(Math.abs(s.ctl.phaseErrMs)).toBeLessThanOrEqual(10)
  })

  it('ошибка фазы больше 120 мс — перемотка B, а не догонялки скоростью', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(s.bPlaying)
    s.deckB()!.el.currentTime += 0.5
    await s.advance(STEP)
    await s.advance(2 * STEP) // подтверждение хода после внутренней перемотки
    expect(Math.abs(s.ctl.phaseErrMs)).toBeLessThan(30)
  })

  it('пауза: B и часы перехода стоят; продолжение — B снова играет', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(s.bPlaying)
    s.deckA.el.pause()
    s.ctl.pause()
    const b = s.deckB()!
    expect(b.el.paused).toBe(true)
    const at = b.el.currentTime
    await s.advance(2)
    expect(b.el.currentTime).toBe(at)
    expect(s.log.promoted).toHaveLength(0)
    s.deckA.el.paused = false
    s.ctl.resume()
    await s.advance(STEP)
    expect(b.el.paused).toBe(false)
  })

  it('перемотка до промоута: B гаснет за 300 мс и освобождается, A снова на своей скорости', async () => {
    const s = setup({ bpmB: 124 })
    await s.toPreroll()
    await s.until(s.bPlaying)
    await s.advance(3)
    expect(s.deckA.el.playbackRate).not.toBe(1)
    s.ctl.cancel()
    expect(s.ctl.phase).toBe('idle')
    expect(s.log.held.at(-1)).toBe(false)
    expect(s.deckA.el.playbackRate).toBe(1)
    expect(s.deckA.gain.at(s.clock() + 0.3)).toBe(1)
    await vi.advanceTimersByTimeAsync(400)
    expect(s.log.released).toContain(s.deckB())
    expect(s.log.promoted).toHaveLength(0)
    // сорванный переход оценить не просят
    expect(s.ctl.done).toBeNull()
  })

  it('«Следующий» до старта B — обычное листание', async () => {
    const s = setup()
    await s.toPreroll()
    expect(s.ctl.finishNow()).toBe(false)
    expect(s.ctl.phase).toBe('idle')
    expect(s.log.promoted).toHaveLength(0)
  })

  it('«Следующий» при играющем B — сразу промоут, A гаснет за 300 мс', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(s.bPlaying)
    expect(s.ctl.finishNow()).toBe(true)
    expect(s.log.promoted).toHaveLength(1)
    expect(s.deckA.gain.at(s.clock() + 0.3)).toBeCloseTo(0, 9)
    await s.advance(0.5)
    expect(s.log.released).toContain(s.deckA)
  })

  it('«Следующий» после промоута — листаем дальше, abort() из load() сразу кладёт обе цепочки в покой', async () => {
    const s = setup({ settings: { type: 'echo' } })
    await s.toPreroll()
    await s.until(() => s.log.promoted.length > 0)
    expect(s.ctl.phase).toBe('promoting')
    expect(s.ctl.finishNow()).toBe(false)
    s.ctl.abort()
    expect(s.ctl.phase).toBe('idle')
    expect(s.log.released).toContain(s.deckA)
    expect(s.deckA.gain.at(s.clock())).toBe(1)
    expect(s.deckB()!.gain.at(s.clock())).toBe(1)
    expect(s.deckB()!.shift).toBe(1)
    expect(s.log.held).toEqual([true, false])
    // прервали после передачи дека: PROMOTE_COMPLETED, потом TRANSITION_COMPLETED aborted=1 (не FAILED)
    const names = s.log.events.map((e) => e.name)
    expect(names.at(-1)).toBe('TRANSITION_COMPLETED')
    expect(names.indexOf('PROMOTE_COMPLETED')).toBeLessThan(names.indexOf('TRANSITION_COMPLETED'))
    expect(s.log.events.at(-1)!.extra).toContain('aborted=1')
    expect(names).not.toContain('TRANSITION_FAILED')
  })

  it('abort() до промоута — TRANSITION_FAILED reason=прервано', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(s.bPlaying)
    s.ctl.abort()
    const failed = s.log.events.filter((e) => e.name === 'TRANSITION_FAILED')
    expect(failed).toHaveLength(1)
    expect(failed[0].extra).toContain('reason=прервано')
    expect(s.log.events.some((e) => e.name === 'TRANSITION_COMPLETED')).toBe(false)
  })

  it('отложенное освобождение старого B не трогает дек нового преролла', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(s.bPlaying)
    const old = s.deckB()!
    s.ctl.cancel()
    s.ctl.abort()
    expect(s.log.released).not.toContain(old)
    s.deckA.el.currentTime = 60
    await s.advance(STEP)
    while (s.ctl.phase === 'planned') {
      s.deckA.el.currentTime += 0.5
      await s.advance(STEP)
    }
    expect(s.log.released).toEqual([old])
    await s.advance(1)
    expect(s.log.released).toEqual([old])
  })

  it('ошибка B до промоута: A доигрывает, эту пару больше не сводим', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(s.bPlaying)
    expect(s.ctl.onDeckError(s.deckB()!.el)).toBe(true)
    expect(s.ctl.phase).toBe('fallback')
    expect(s.deckA.el.paused).toBe(false)
    expect(s.consider()).toBe(false)
  })

  it('B загрузился позже старта — откат на обычный кроссфейд', async () => {
    const s = setup({ loadDelaySec: 12 })
    await s.toPreroll()
    const fallbacks: { kind: string; beatmatch: boolean }[] = []
    s.ctl.onFallback = (stat) => fallbacks.push(stat)
    await s.until(() => s.ctl.phase === 'fallback')
    expect(fallbacks).toHaveLength(1)
    expect(fallbacks[0].kind).toBe('bass')
    expect(s.log.promoted).toHaveLength(0)
    expect(s.log.held).toEqual([true, false])
    expect(s.log.released).toHaveLength(1)
    expect(s.consider()).toBe(false)
  })

  it('late preroll suppresses retries for this playback, not the next playback of the same pair', async () => {
    const s = setup({ loadDelaySec: 12 })
    await s.toPreroll()
    await s.until(() => s.ctl.phase === 'fallback')
    expect(s.ctl.failedFor('a', 'b')).toBe(true)
    expect(s.consider()).toBe(false)
    expect(s.log.loads).toBe(1)

    s.ctl.abort() // Player.load before starting a fresh playback of A
    s.deckA.el.currentTime = 0
    expect(s.consider()).toBe(true)
    await s.advance(STEP)
    expect(s.ctl.phase).toBe('planned')
    expect(s.ctl.failedFor('a', 'b')).toBe(false)
  })

  it('changing the queue pair forgets a slow preroll even without reloading A', async () => {
    const s = setup({ loadDelaySec: 12 })
    await s.toPreroll()
    await s.until(() => s.ctl.phase === 'fallback')
    expect(s.consider()).toBe(false)
    s.setNext('c')
    s.consider()
    s.setNext('b')
    s.deckA.el.currentTime = 0
    expect(s.consider()).toBe(true)
    await s.advance(STEP)
    expect(s.ctl.phase).toBe('planned')
  })

  it('выключили сведение во время перехода — переход доигрывает', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(() => s.ctl.phase === 'running')
    s.setEnabled(false)
    await s.until(() => s.log.promoted.length > 0)
    expect(s.log.promoted).toHaveLength(1)
  })

  it('перемотка, пока снимается сдвиг тона после перехода, — громкость и тон B не дёргаются', async () => {
    const s = setup({ loudB: -6, keyB: 2 })
    await s.toPreroll()
    await s.until(() => s.log.held.length === 2)
    await s.advance(3)
    expect(s.ctl.phase).toBe('promoting')
    expect(s.deckB()!.gain.at(s.clock())).toBeCloseTo(1, 6)
    s.ctl.cancel()
    expect(s.deckB()!.gain.at(s.clock() + 0.3)).toBeCloseTo(1, 6)
    expect(s.log.held).toEqual([true, false])
  })

  it('B убрали из очереди во время перехода — переход гаснет, B не становится текущим', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(s.bPlaying)
    s.setNext('c')
    await s.advance(STEP)
    expect(s.ctl.phase).toBe('idle')
    await s.advance(1)
    expect(s.log.promoted).toHaveLength(0)
    expect(s.log.released).toContain(s.deckB())
  })

  it('дистанционное отключение: начатый переход доигрывает, следующий не начинается', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(() => s.ctl.phase === 'running')
    s.setEnabled(false)
    s.setRemotelyOff(true)
    await s.until(() => s.log.promoted.length > 0)
    expect(s.log.promoted).toHaveLength(1)
    expect(s.log.released).not.toContain(s.deckB())
    // следующий переход (другая пара) уже не начинается
    const loads = s.log.loads
    s.setNext('c')
    await s.advance(1)
    expect(s.consider()).toBe(false)
    expect(s.log.loads).toBe(loads)
  })

  it('дистанционное отключение не обрывает уже слышный B в фазе преролла', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(s.bPlaying)
    s.setEnabled(false)
    s.setRemotelyOff(true)
    expect(s.consider()).toBe(true)
    expect(s.ctl.phase).not.toBe('idle')
    expect(s.log.released).not.toContain(s.deckB())
    await s.until(() => s.log.promoted.length > 0)
    expect(s.log.promoted).toHaveLength(1)
  })

  it('дистанционное отключение до старта B снимает план тихо и заново его не строит', async () => {
    const s = setup({ loadDelaySec: 5 })
    await s.toPreroll()
    s.setEnabled(false)
    s.setRemotelyOff(true)
    await s.advance(STEP)
    expect(s.ctl.phase).toBe('idle')
    await s.advance(2)
    expect(s.ctl.phase).toBe('idle')
    expect(s.consider()).toBe(false)
  })

  it('ручное выключение сведения в фазе преролла (не дистанционное) по-прежнему снимает переход', async () => {
    const s = setup({ loadDelaySec: 5 })
    await s.toPreroll()
    s.setEnabled(false)
    expect(s.consider()).toBe(false)
    expect(s.ctl.phase).toBe('idle')
  })

  it('ошибка B помечает пару для карточки «будет кроссфейд»', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(s.bPlaying)
    expect(s.ctl.failedFor('a', 'b')).toBe(false)
    s.ctl.onDeckError(s.deckB()!.el)
    expect(s.ctl.failedFor('a', 'b')).toBe(true)
    expect(s.ctl.failedFor('a', 'c')).toBe(false)
  })

  it('выключили сведение до старта B — план тихо забыт', async () => {
    const s = setup({ loadDelaySec: 5 })
    await s.toPreroll()
    s.setEnabled(false)
    await s.advance(STEP)
    expect(s.ctl.phase).toBe('idle')
    expect(s.log.held).toEqual([true, false])
  })
  it('синк с разным BPM: сглаженная фазовая поправка исчезает к снятию удержания', async () => {
    const s = setup({ bpmB: 124, soundB: { rate: 1.07, pitch: 0, linked: false } })
    await s.toPreroll()
    await s.until(s.bPlaying)
    const b = s.deckB()!.el
    const first = b.rateWrites.length
    // перед самым промоутом B чуть отстал: идёт подстройка фазы, скорость B не равна своей — как раз момент прыжка
    const endMs = s.ctl.current!.plan.endAMs
    let nudged = false
    await s.until(() => {
      if (!nudged && s.deckA.el.currentTime * 1000 >= endMs - 400) {
        nudged = true
        b.currentTime -= 0.04
      }
      return s.log.promoted.length > 0
    })
    expect(nudged).toBe(true)
    await s.until(() => s.ctl.phase === 'idle')
    // с первого слышимого B до промоута: только подстройка к сетке (поправка фазы до 2 %)
    const atPromote = s.log.events.find((e) => e.name === 'PROMOTE_NEW_DECK_ACTIVATED')!.bWrites
    expect(atPromote).toBeGreaterThan(first)
    for (const w of b.rateWrites.slice(first, atPromote)) expect(Math.abs(w.to - w.from)).toBeLessThanOrEqual(0.03)
    for (const w of b.rateWrites.slice(atPromote)) expect(Math.abs(w.to - w.from)).toBeLessThanOrEqual(0.003)
    expect(s.log.releaseRates).toEqual([1.07])
    expect(s.log.held).toEqual([true, false])
  })

  it('на хвосте эха B меняет скорость до снятия удержания и завершает на актуальной цели', async () => {
    const s = setup({ settings: { type: 'echo' }, soundB: { rate: 1, pitch: 0, linked: false } })
    await s.toPreroll()
    await s.until(() => s.log.promoted.length > 0)
    const b = s.deckB()!.el
    const before = b.playbackRate
    s.setTargetRate(0.85)
    await s.advance(STEP)
    expect(s.log.held).toEqual([true])
    expect(b.playbackRate).toBeLessThan(before)
    expect(b.playbackRate).toBeGreaterThan(0.85)
    await s.until(() => s.log.releaseRates.length > 0)
    expect(s.log.releaseRates).toEqual([0.85])
    expect(b.paused).toBe(false)
    const writes = b.rateWrites.length
    await s.advance(1.65)
    expect(b.rateWrites).toHaveLength(writes)
  })

  it('журнал: один id на весь переход, события передачи дека идут по порядку', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(() => s.ctl.phase === 'idle')
    await s.advance(1.5)
    const names = s.log.events.map((e) => e.name)
    const ids = new Set(s.log.events.map((e) => e.info?.id))
    expect(ids.size).toBe(1)
    expect([...ids][0]).toMatch(/^t\d+-[0-9a-f]{4}$/)
    const order = [
      'TRANSITION_STARTED',
      'TRANSITION_PREROLL_STARTED',
      'TRANSITION_PREROLL_COMPLETED',
      'TRANSITION_SECOND_DECK_STARTED',
      'TRANSITION_CROSSFADE_STARTED',
      'TRANSITION_PROMOTING_STARTED',
      'PROMOTE_STARTED',
      'PROMOTE_NEW_DECK_ACTIVATED',
      'PROMOTE_PRIMARY_DECK_SWITCHED',
      'PROMOTE_OLD_DECK_STOPPED',
      'PROMOTE_OLD_DECK_RELEASED',
      'PROMOTE_COMPLETED',
      'TRANSITION_COMPLETED',
    ]
    // сведение доиграло раньше, чем отпущен A, — `TRANSITION_COMPLETED` всё равно последний, после `PROMOTE_COMPLETED`
    expect(names).toContain('TRANSITION_COMPLETED')
    const at = order.map((n) => names.indexOf(n))
    expect(at.every((k) => k >= 0)).toBe(true)
    expect(at).toEqual([...at].sort((x, y) => x - y))
    // прогресс идёт раз в секунду, пока сводим громкости: ни одного дубля подряд на одной секунде
    expect(names).toContain('TRANSITION_CROSSFADE_PROGRESS')
    const progress = s.log.events.find((e) => e.name === 'TRANSITION_CROSSFADE_PROGRESS')!
    expect(progress.extra).toMatch(/bar=-?[\d.]+ progress=[\d.]+ gainA=[\d.]+ gainB=[\d.]+/)
    // active: до передачи A, после — B
    const ev = (n: string) => s.log.events.find((e) => e.name === n)!.info!
    expect([ev('PROMOTE_NEW_DECK_ACTIVATED').activeFrom, ev('PROMOTE_NEW_DECK_ACTIVATED').activeTo]).toEqual(['A', 'A'])
    expect([ev('PROMOTE_PRIMARY_DECK_SWITCHED').activeFrom, ev('PROMOTE_PRIMARY_DECK_SWITCHED').activeTo]).toEqual(['A', 'B'])
    expect(ev('PROMOTE_OLD_DECK_STOPPED').opMs).toBe(1)
    expect(ev('PROMOTE_OLD_DECK_RELEASED').opMs).toBe(2)
    expect(ev('TRANSITION_COMPLETED').activeTo).toBe('B')
    // времена не убывают
    const since = s.log.events.map((e) => e.info!.sinceMs)
    expect(since).toEqual([...since].sort((x, y) => x - y))
  })

  it('эхо: хвост A не режется через 300 мс после промоута — A отпускает wrapUp', async () => {
    const s = setup({ settings: { type: 'echo' } })
    await s.toPreroll()
    const plan = s.ctl.current!.plan
    const curves = curvesFor(plan, NYQUIST)
    expect(curves.promoteBar).toBeLessThan(curves.endBar)
    await s.until(() => s.log.promoted.length > 0)
    expect(s.log.held).toEqual([true])
    await s.advance(0.5)
    // раньше A отпускался ровно здесь — и эхо обрывалось
    expect(s.log.released).not.toContain(s.deckA)
    expect(s.log.events.some((e) => e.name === 'PROMOTE_OLD_DECK_STOPPED')).toBe(false)
    await s.until(() => s.log.held.length === 2)
    await s.advance(1.1)
    expect(s.log.released).toContain(s.deckA)
    expect(s.log.events.some((e) => e.name === 'PROMOTE_COMPLETED')).toBe(true)
  })

  it('пауза в окне эха (дек передан, A ещё звучит) — A отпускается сразу, а не тянет поток на паузе', async () => {
    const s = setup({ settings: { type: 'echo' } })
    await s.toPreroll()
    await s.until(() => s.log.promoted.length > 0)
    expect(s.log.released).not.toContain(s.deckA)
    s.ctl.pause()
    expect(s.log.released).toContain(s.deckA)
    expect(s.deckA.el.paused).toBe(true)
    const names = s.log.events.map((e) => e.name)
    expect(names).toContain('PROMOTE_COMPLETED')
    // дальше всё идёт как обычно: после resume переход доводится, A второй раз не отпускается
    s.ctl.resume()
    await s.until(() => s.ctl.phase === 'idle')
    await s.advance(1.5)
    expect(s.log.released.filter((d) => d === s.deckA)).toHaveLength(1)
    const after = s.log.events.map((e) => e.name)
    expect(after.filter((n) => n === 'PROMOTE_COMPLETED')).toHaveLength(1)
    expect(after.at(-1)).toBe('TRANSITION_COMPLETED')
  })

  it('отмена до промоута — TRANSITION_FAILED с причиной и тем же id', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(s.bPlaying)
    s.ctl.cancel()
    const failed = s.log.events.filter((e) => e.name === 'TRANSITION_FAILED')
    expect(failed).toHaveLength(1)
    expect(failed[0].extra).toContain('reason=отмена')
    expect(failed[0].info!.id).toBe(s.log.events[0].info!.id)
    expect(s.log.events.some((e) => e.name === 'TRANSITION_COMPLETED')).toBe(false)
  })

  it('ошибка B и поздняя загрузка — TRANSITION_FAILED с причиной', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(s.bPlaying)
    s.ctl.onDeckError(s.deckB()!.el)
    expect(s.log.events.filter((e) => e.name === 'TRANSITION_FAILED').map((e) => e.extra)).toEqual([expect.stringContaining('reason=ошибка_B')])

    const late = setup({ loadDelaySec: 12 })
    await late.toPreroll()
    await late.until(() => late.ctl.phase === 'fallback')
    const names = late.log.events.map((e) => e.name)
    expect(names).toContain('TRANSITION_PREROLL_COMPLETED')
    const done = late.log.events.find((e) => e.name === 'TRANSITION_PREROLL_COMPLETED')!
    expect(done.extra).toContain('ok=0')
    expect(late.log.events.at(-1)!.name).toBe('TRANSITION_FAILED')
    expect(late.log.events.at(-1)!.extra).toContain('reason=поздняя_загрузка')
    expect(done.extra).toContain('reason=поздняя_загрузка')
  })

  it('прямой файл WebKit начинает готовиться заранее, при выравнивании часов B не гаснет', async () => {
    const s = setup()
    await s.toPreroll()
    const b = s.deckB()!
    b.startDelay = .35
    await s.until(s.bUnpaused)
    await s.advance(.25)
    expect(s.bPlaying()).toBe(false)
    await s.advance(.15)
    expect(s.bPlaying()).toBe(true)
    s.freeze(b, true)
    await s.advance(.35)
    s.freeze(b, false)
    await s.advance(.25)
    expect(s.log.events.some(e => e.name === 'DECK_STALL')).toBe(false)
    await s.until(() => s.log.promoted.length === 1)
    expect(s.log.promoted[0].deck).toBe(b)
  })

  it('компенсация задержки не подменяет фактический старт файла', async () => {
    const s = setup()
    await s.toPreroll()
    const b = s.deckB()!
    b.startDelay = .35
    s.freeze(b, true)
    await s.until(s.bUnpaused)
    await s.advance(.85)
    expect(s.bPlaying()).toBe(false)
    expect(s.log.promoted).toHaveLength(0)
    expect(s.log.events.some(e => e.name === 'TRANSITION_FAILED')).toBe(true)
  })

  it('DECK_STALL: время B стоит ≥150 мс при играющем деке — строка, потом итог', async () => {
    const s = setup()
    await s.toPreroll()
    await s.until(s.bPlaying)
    await s.advance(0.3)
    expect(s.log.events.some((e) => e.name === 'DECK_STALL')).toBe(false)
    s.freeze(s.deckB()!, true)
    await s.advance(0.5)
    const stalls = () => s.log.events.filter((e) => e.name === 'DECK_STALL')
    expect(stalls()).toHaveLength(1)
    expect(stalls()[0].extra).toMatch(/^deck=B ms=\d+ rate=[\d.]+ ongoing=1$/)
    s.freeze(s.deckB()!, false)
    await s.advance(0.2)
    expect(stalls()).toHaveLength(2)
    expect(Number(/ms=(\d+)/.exec(stalls()[1].extra)![1])).toBeGreaterThanOrEqual(300)
  })
})

describe('musical timing inputs', () => {
  it('переход на новую карту влияет на план только до подготовки второй деки', async () => {
    const s = setup()
    await s.advance(STEP)
    const old = s.ctl.next
    expect(old).not.toBeNull()
    s.upgrade('a')
    await s.advance(STEP)
    expect(s.ctl.next).not.toBe(old)
    await s.toPreroll()
    const planned = s.ctl.next
    s.upgrade('b')
    await s.advance(STEP)
    expect(s.ctl.next).toBe(planned)
    expect(s.log.loads).toBe(1)
  })

  it('не снимает уже подготовленную B после поздней строки и оценки', async () => {
    const settings: Partial<BlendSettings> = { type: 'smooth', timing: { mode: 'auto' } }
    const s = setup({ settings })
    await s.toPreroll()
    const planned = s.ctl.next
    s.setVocal({ revision: 2, timing: { confidence: 0.95, spans: [{ startMs: 91_000, endMs: 94_000, role: 'main' }] } })
    settings.ratings = { smooth: -1 }
    await s.advance(STEP)
    expect(s.ctl.next).toBe(planned)
    await s.until(() => s.ctl.started(), 15)
    expect(s.log.loads).toBe(1)
  })

  it('без синхронизации 100 → 71 за четверть такта A проходит 600 мс B', async () => {
    const s = setup({ bpmA: 100, bpmB: 71, settings: { type: 'filter', tempoTolPct: 0 } })
    await s.advance(STEP)
    const plan = s.ctl.next!.plan
    expect(plan.sync).toBe(false)
    expect(expectedB(plan, track('b', 71), plan.inAtBar + 0.25) - plan.inMs).toBeCloseTo(600, 4)
  })

  it('updates the plan when synchronized evidence improves but does not touch a running transition', async () => {
    const s = setup({ settings: { type: 'smooth', timing: { mode: 'auto' }, cutSec: 30, lengthSec: 6 } })
    await s.advance(STEP)
    expect(s.ctl.next?.plan.timingReason).toBeUndefined()
    const first = s.ctl.next!.plan.outMs
    s.setVocal({ revision: 1, timing: { confidence: 0.9, spans: [{ startMs: 91_000, endMs: 94_000, role: 'main' }] } })
    await s.advance(STEP)
    expect(s.ctl.next?.plan.timingReason).toBe('afterVocal')
    expect(s.ctl.next!.plan.outMs).toBeLessThan(first)
    await s.toPreroll()
    await s.until(() => s.ctl.started(), 10)
    const running = s.ctl.current
    s.setVocal(undefined)
    await s.advance(STEP)
    expect(s.ctl.current).toBe(running)
    expect(s.log.loads).toBe(1)
  })


})

describe('one fixed tempo across both decks', () => {
  const target = makeFixedTempoTarget(track('a', 150), 1)!

  it('does not apply the incoming personal speed a second time and keeps the base on handoff', async () => {
    const s = setup({ bpmA: 150, bpmB: 145, tempoTarget: target, soundB: { rate: 1.22, pitch: 0, linked: true } })
    await s.toPreroll()
    await s.until(() => s.bPlaying(), 10)
    const b = s.deckB()!
    expect(b.el.preservesPitch).toBe(true)
    expect(s.ctl.current?.plan).toMatchObject({ tempoA: 150, tempoB: 150, beatRatio: 1 })
    s.deckA.el.pause()
    s.ctl.pause()
    expect(b.el.paused).toBe(true)
    await s.deckA.el.play()
    s.ctl.resume()
    await s.until(() => s.log.promoted.length === 1, 25)
    expect(b.el.playbackRate).toBeCloseTo(150 / 145, 8)
    expect(s.deckA.el.playbackRate).toBe(1)
    expect(s.log.released).not.toContain(b)
  })

  it('refuses to pass an unrelated half-tempo grid off as the same fixed tempo', async () => {
    const s = setup({ bpmA: 150, bpmB: 75, tempoTarget: target })
    await s.advance(STEP)
    expect(s.ctl.next).toBeNull()
    expect(s.ctl.failedFor('a', 'b')).toBe(true)
    expect(s.log.loads).toBe(0)
  })
})


describe('Windows handoff waits for the incoming media clock after the final seek', () => {
  const smooth = () => setup({ bpmA: 128, bpmB: 87, settings: { type: 'smooth', tempoTolPct: 0 } })

  it('pending play times out even though B has already claimed !paused and its clock advances', async () => {
    const s = smooth()
    const fallback = vi.fn()
    s.ctl.onFallback = fallback
    await s.toPreroll()
    const b = s.deckB()!
    let resolve!: () => void
    const pending = new Promise<void>((done) => { resolve = done })
    const play = vi.fn(() => { b.el.paused = false; return pending })
    b.el.play = play
    await s.until(s.bUnpaused)
    const start = b.el.currentTime
    await s.advance(0.35)
    expect(b.el.currentTime).toBeGreaterThan(start)
    expect(s.deckA.gain.at(s.clock())).toBe(1)
    expect(b.gain.at(s.clock())).toBe(0)
    expect(s.ctl.phase).toBe('prerolling')
    await s.advance(0.6)
    expect(s.ctl.phase).toBe('fallback')
    expect(s.ctl.failedFor('a', 'b')).toBe(true)
    expect(s.ctl.straightReason('a', 'b')).toBe('output')
    expect(s.ctl.straightReason('a', 'c')).toBeNull()
    expect(s.ctl.needsStraightHandoff('a', 'b')).toBe(true)
    expect(s.ctl.needsStraightHandoff('a', 'c')).toBe(false)
    expect(fallback).toHaveBeenCalledTimes(1)
    expect(s.log.released).toEqual([b])
    resolve()
    await s.advance(2)
    expect(play).toHaveBeenCalledTimes(1)
    expect(s.log.promoted).toHaveLength(0)
    expect(s.deckA.el.paused).toBe(false)
    expect(s.ctl.finishNow()).toBe(false)
    s.ctl.abort()
    expect(s.ctl.needsStraightHandoff('a', 'b')).toBe(false)
  })

  it('resolved play and a single seek jump cannot fake transport; missing data fails once', async () => {
    const s = smooth()
    await s.toPreroll()
    const b = s.deckB()!
    b.el.seeking = true
    b.el.readyState = 1
    s.freeze(b, true)
    await s.until(s.bUnpaused)
    b.el.currentTime += 1
    await s.advance(0.25)
    expect(s.deckA.gain.at(s.clock())).toBe(1)
    b.el.seeking = false
    b.el.readyState = 4
    await s.advance(0.7)
    expect(s.ctl.phase).toBe('fallback')
    expect(s.log.promoted).toHaveLength(0)
    expect(s.log.released).toEqual([b])
  })

  it('a delayed but valid start fades from the existing gains and promotes even without a level reading', async () => {
    const s = smooth()
    await s.toPreroll()
    const b = s.deckB()!
    b.el.seeking = true
    s.freeze(b, true)
    await s.until(s.bUnpaused)
    await s.advance(0.3)
    expect(s.deckA.gain.at(s.clock())).toBe(1)
    expect(b.gain.at(s.clock())).toBe(0)
    b.el.seeking = false
    s.freeze(b, false)
    await s.until(() => s.ctl.phase === 'running')
    expect(s.deckA.gain.at(s.clock())).toBe(1)
    expect(b.gain.at(s.clock())).toBe(0)
    expect(b.gain.at(s.clock() + STEP / 2)).toBeGreaterThan(0)
    await s.until(() => s.log.promoted.length === 1)
    await s.advance(1)
    expect(s.log.promoted).toHaveLength(1)
    expect(s.log.released).toEqual([s.deckA])
  })

  it('a rejected play leaves A playing and reports only one fallback to normal next', async () => {
    const s = smooth()
    const fallback = vi.fn()
    s.ctl.onFallback = fallback
    await s.toPreroll()
    s.deckB()!.el.play = () => Promise.reject(new Error('decoder failed'))
    await s.advance(8)
    expect(s.ctl.phase).toBe('fallback')
    expect(s.deckA.gain.at(s.clock())).toBe(1)
    expect(s.deckA.el.paused).toBe(false)
    expect(s.ctl.finishNow()).toBe(false)
    expect(fallback).toHaveBeenCalledTimes(1)
    expect(s.log.promoted).toHaveLength(0)
  })

  it('manual next cancels a pending start; late success cannot promote or also trigger fallback', async () => {
    const s = smooth()
    const fallback = vi.fn()
    s.ctl.onFallback = fallback
    await s.toPreroll()
    const b = s.deckB()!
    let resolve!: () => void
    b.el.play = () => { b.el.paused = false; return new Promise<void>((done) => { resolve = done }) }
    await s.until(s.bUnpaused)
    expect(s.ctl.finishNow()).toBe(false)
    // The owner now takes the ordinary next path and no longer considers A → B.
    s.setEnabled(false)
    resolve()
    await s.advance(0.4)
    expect(s.log.released).toContain(b)
    expect(s.log.promoted).toHaveLength(0)
    expect(fallback).not.toHaveBeenCalled()
  })

  it('pause abandons only the old start request; its late rejection cannot break the resumed deck', async () => {
    const s = smooth()
    const fallback = vi.fn()
    s.ctl.onFallback = fallback
    await s.toPreroll()
    const b = s.deckB()!
    let reject!: () => void
    b.el.play = vi.fn().mockImplementationOnce(() => {
      b.el.paused = false
      return new Promise<void>((_, fail) => { reject = () => fail(new Error('aborted by pause')) })
    }).mockImplementation(() => { b.el.paused = false; return Promise.resolve() })
    await s.until(s.bUnpaused)
    s.ctl.pause()
    s.deckA.el.pause()
    expect(b.el.paused).toBe(true)
    await s.advance(1)
    expect(fallback).not.toHaveBeenCalled()
    s.deckA.el.paused = false
    s.ctl.resume()
    await s.until(s.bPlaying)
    reject()
    await s.until(() => s.log.promoted.length === 1)
    expect(fallback).not.toHaveBeenCalled()
  })

  it('losing the media clock after a successful start cannot promote B at the planned end', async () => {
    const s = smooth()
    const fallback = vi.fn()
    s.ctl.onFallback = fallback
    await s.toPreroll()
    await s.until(() => s.ctl.phase === 'running')
    const b = s.deckB()!
    const plan = s.ctl.current!.plan
    s.freeze(b, true)
    s.deckA.el.currentTime = (plan.endAMs - 600) / 1000
    await s.advance(1.3)
    expect(s.log.promoted).toHaveLength(0)
    expect(s.log.released).toEqual([b])
    expect(s.deckA.gain.at(s.clock())).toBe(1)
    expect(fallback).toHaveBeenCalledTimes(1)
    expect(s.ctl.finishNow()).toBe(false)
  })

  it('a late phase correction invalidates the previous evidence until clock moves after its seek', async () => {
    const s = setup({ bpmB: 126 })
    await s.toPreroll()
    await s.until(() => s.ctl.phase === 'running')
    const b = s.deckB()!
    const plan = s.ctl.current!.plan
    s.deckA.el.currentTime = plan.endAMs / 1000
    await s.advance(STEP)
    expect(s.ctl.phaseErrMs).not.toBe(0)
    expect(s.log.promoted).toHaveLength(0)
    b.el.seeking = true
    s.freeze(b, true)
    await s.advance(0.25)
    expect(s.log.promoted).toHaveLength(0)
    b.el.seeking = false
    s.freeze(b, false)
    await s.until(() => s.log.promoted.length === 1)
    expect(s.log.promoted[0].deck).toBe(b)
  })

  it('manual or ended next during rebuffering or unresolved resume cannot adopt previous B', async () => {
    for (const state of ['rebuffering', 'resume'] as const) {
      const s = smooth()
      await s.toPreroll()
      await s.until(() => s.ctl.phase === 'running')
      const b = s.deckB()!
      if (state === 'rebuffering') b.el.readyState = 1
      else {
        s.ctl.pause()
        b.el.play = () => { b.el.paused = false; return new Promise<void>(() => {}) }
        s.ctl.resume()
      }
      expect(s.ctl.finishNow()).toBe(false)
      expect(s.log.promoted).toHaveLength(0)
      s.setEnabled(false)
      await s.advance(0.4)
      expect(s.log.released).toEqual([b])
    }
  })
})

describe('F07 • уточнения по паре', () => {
  it('Авто меняет вход, очистка возвращает прежний стык', async () => {
    let reason: 'entry' | undefined
    const s = setup({ settings: { type: 'auto', timing: { mode: 'auto' } },
      feedbackRevision: () => reason ?? '',
      feedback: async () => ({ key: 'pair', current: () => true, note: reason && { reason, outMs: 108750, inMs: 0 } }),
    })
    await s.advance(STEP)
    const initial = s.ctl.next!.plan
    expect(initial.inMs).toBe(0)
    reason = 'entry'
    await s.advance(STEP)
    expect(s.ctl.next!.plan.inMs).toBeGreaterThan(0)
    reason = undefined
    await s.advance(STEP)
    expect(s.ctl.next!.plan).toEqual(initial)
  })

  it('переход уже готовится во втором деке, новая оценка его не перезапускает', async () => {
    let revision = '1'
    const s = setup({ settings: { type: 'auto' }, feedbackRevision: () => revision })
    await s.toPreroll()
    const planned = s.ctl.next
    revision = '2'
    await s.advance(STEP)
    expect(s.ctl.next).toBe(planned)
    expect(s.log.loads).toBe(1)
  })

  it('в карточку оценки попадает только доведённая пара, в статистику не попадают уточнения', async () => {
    const binding = { key: 'pair', current: () => true, note: { reason: 'entry' as const, outMs: 108750, inMs: 0 } }
    const s = setup({ settings: { type: 'auto' }, feedback: async () => binding })
    await s.toPreroll()
    const prepared = s.ctl.next!.feedback
    expect(prepared?.binding).toBe(binding)
    expect(s.ctl.done).toBeNull()
    await s.until(() => s.log.promoted.length > 0)
    expect(s.ctl.done?.feedback).toBe(prepared)
    expect(s.ctl.done?.stat).not.toHaveProperty('feedback')
    expect(JSON.stringify(s.ctl.done?.stat)).not.toContain('entry')
  })

  it('для явно заданного вида уточнение не переставляет план', async () => {
    const binding = { key: 'pair', current: () => true, note: { reason: 'entry' as const, outMs: 108750, inMs: 0 } }
    const settings = { type: 'bass' as const }
    const plain = setup({ settings })
    const rated = setup({ settings, feedback: async () => binding })
    await plain.advance(STEP)
    await rated.advance(STEP)
    expect(rated.ctl.next?.feedback?.binding).toBe(binding)
    expect(rated.ctl.next?.plan).toEqual(plain.ctl.next?.plan)
  })
})

it('не заменяет защищённую паузу выбором CutLimit или запасным кроссфейдом', async () => {
  const s = setup({ settings: { type: 'auto', timing: { mode: 'auto' } } })
  const a = s.analysis('a')
  a.sections = [
    { bar: 55, role: 'break', confidence: 0.8 },
    { bar: 63, role: 'outro', confidence: 0.8 },
  ]
  s.deckA.el.currentTime = 60
  await s.advance(STEP)
  expect(s.ctl.next).toBeNull()
  expect(s.ctl.straightReason('a', 'b')).toBe('pause')
  expect(s.ctl.needsStraightHandoff('a', 'b')).toBe(true)
  expect(s.ctl.needsStraightHandoff('a', 'c')).toBe(false)
  s.setEnabled(false)
  expect(s.consider()).toBe(false)
  expect(s.ctl.needsStraightHandoff('a', 'b')).toBe(false)
})


describe('BLEND-PREVIEW-01: decoded analysis is not the active stream extent', () => {
  it('does not plan or promote a 30s cached map at 16–30s of a 184.62s deck', async () => {
    const s = setup({ bpmA: 86.7, bpmB: 82.5, settings: { type: 'echo' } })
    s.replaceAnalysis({ ...track('a', 86.7, 10), phrases: [{ bar: 0, kind: 'body' }] as Phrase[] })
    s.setDuration(184_620)
    s.deckA.el.currentTime = 16.27
    await s.advance(14)
    expect(s.ctl.next).toBeNull()
    expect(s.ctl.failedFor('a', 'b')).toBe(true)
    expect(s.ctl.failedFor('a', 'c')).toBe(false)
    expect(s.log.loads).toBe(0)
    expect(s.log.promoted).toHaveLength(0)
  })

  it('lets the same pair recover when the cached extent is corrected', async () => {
    const s = setup({ settings: { type: 'drop' } })
    const matching = s.analysis('a')
    s.replaceAnalysis(track('a', 128, 16))
    s.deckA.el.currentTime = 16
    expect(s.consider()).toBe(false)
    expect(s.ctl.failedFor('a', 'b')).toBe(true)
    s.replaceAnalysis(matching)
    await s.advance(STEP)
    expect(s.ctl.failedFor('a', 'b')).toBe(false)
    expect(s.ctl.next?.plan.kind).toBe('drop')
  })

  it('drops a cached plan if the active duration is revised before B becomes audible', async () => {
    const s = setup()
    s.deckA.el.currentTime = 60
    await s.advance(STEP)
    expect(s.ctl.next).not.toBeNull()
    s.setDuration(184_620)
    expect(s.consider()).toBe(false)
    expect(s.ctl.next).toBeNull()
    expect(s.log.loads).toBe(0)
    expect(s.log.promoted).toHaveLength(0)
  })

  it.each([
    { state: 'preview' as const, durationMs: 30_000 },
    { state: 'unknown' as const, durationMs: 0 },
    { state: 'full' as const, durationMs: 30_000 },
  ])('never starts or promotes B with unsafe extent $state', async (extentB) => {
    const s = setup({ extentB })
    s.deckA.el.currentTime = 60
    await s.advance(STEP)
    await s.until(() => s.log.released.length > 0, 60)
    expect(s.log.loads).toBe(1)
    expect(s.bPlaying()).toBe(false)
    expect(s.log.promoted).toHaveLength(0)
    expect(s.ctl.finishNow()).toBe(false)
  })

})

describe('ожидание плана «На дроп»', () => {
  it('сообщает об отсутствии плана для короткого исходящего трека', () => {
    const s = setup({ settings: { type: 'drop' } })
    s.setDuration(55_000)
    expect(s.consider()).toBe(false)
    expect(s.ctl.failedFor('a', 'b')).toBe(true)
  })

  it('передаёт управление обычному переходу, если карта B готова после последней точки входа', async () => {
    const s = setup({ settings: { type: 'drop' } })
    s.setNext('c')
    s.deckA.el.currentTime = 121
    expect(s.consider()).toBe(false)
    expect(s.ctl.failedFor('a', 'c')).toBe(false)
    s.replaceAnalysis(track('c'))
    await s.advance(STEP)
    expect(s.ctl.next).toBeNull()
    expect(s.ctl.failedFor('a', 'c')).toBe(true)
    expect(s.consider()).toBe(false)
    expect(s.log.loads).toBe(0)
  })

  it('оставляет обычный переход, если локальные настройки B не ответили', async () => {
    const sound = { rate: 1, pitch: 0, linked: false }
    let reply!: (value: OwnSound) => void
    const readSound = vi.fn(() => new Promise<OwnSound>(resolve => { reply = resolve }))
    const s = setup({ settings: { type: 'drop' }, readSound })
    s.deckA.el.currentTime = 16
    expect(s.consider()).toBe(true)
    await s.advance(3)
    expect(s.ctl.failedFor('a', 'b')).toBe(true)
    expect(s.consider()).toBe(false)
    expect(s.ctl.needsStraightHandoff('a', 'b')).toBe(false)
    reply(sound)
    await s.advance(STEP)
    expect(s.ctl.next).toBeNull()
    expect(readSound).toHaveBeenCalledTimes(1)

    readSound.mockResolvedValue(sound)
    s.ctl.abort()
    await s.advance(STEP)
    expect(s.ctl.next?.plan.kind).toBe('drop')
  })

  it('готовит план с настройками B, если к дедлайну нет только заметки о паре', async () => {
    const soundB = { rate: 1, pitch: 2, linked: false }
    const s = setup({ settings: { type: 'drop' }, soundB, feedback: () => new Promise(() => {}) })
    s.deckA.el.currentTime = 16
    expect(s.consider()).toBe(true)
    await s.advance(3)
    expect(s.ctl.failedFor('a', 'b')).toBe(false)
    expect(s.ctl.next?.plan.kind).toBe('drop')
    expect(s.ctl.next?.feedback).toBeUndefined()
  })
})
