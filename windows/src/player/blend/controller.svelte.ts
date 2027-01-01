// Контроллер сведения (docs/BLEND.md §6): выбирает план, заранее грузит B во второй дек, раз в 50 мс ведёт
// кривые обеих цепочек, общий темп и фазу B, в нужный такт отдаёт B плееру («принять играющий дек», §6.5).
// Плеер знает о нём только через `BlendHost`, поэтому всё ядро гоняется в тестах на поддельных деках.

import type { TrackSound } from '../../lib/api'
import { scheduleBlendTick } from './tick'
import { GLIDE_MS, glideRate } from '../rate-glide'
import { analysisMatchesPlaybackDuration } from '../truncated'
import type { BlendAnalysis } from './analysis'
import { type ChainLike, deckValues, freezeDeck, rampDeck, scheduleDeck, setDeck, trimAt } from './automation'
import { type BlendCurves, curvesFor, tempoAt } from './curves'
import type { TransitionStat } from '../../lib/telemetry'
import { protectedPauseEnd, type VocalTiming } from './tail'
import { fixedTempoRate, pitchAtUserRate, type FixedTempoTarget } from './fixed-tempo'
import { barMs, type BlendKind, type BlendTiming, type BlendType, plan as planTransitions, type TransitionPlan } from './planner'
import { newTraceId } from './trace'
import { preferForPair, type PairBinding, type PairFeedback } from './pair-feedback'

/** То, что контроллер трогает у `<audio>`. */
export interface MediaLike {
  currentTime: number
  playbackRate: number
  preservesPitch: boolean
  paused: boolean
  readonly seeking: boolean
  readonly readyState: number
  play(): Promise<void>
  pause(): void
}

export interface BlendDeck {
  /** Секунды между запуском файла и появлением звука в графе. */
  startDelay?: number
  /** Independent, live evidence for the mounted playback source. */
  extent?(): { state: 'preview' | 'unknown' | 'full'; durationMs: number }
  el: MediaLike
  chain: ChainLike
}

/** Собственный звук трека («Для этого трека» или 1×). */
export interface OwnSound {
  rate: number
  pitch: number
  linked: boolean
  /** Уже прочитанный профиль B; undefined — чтение не удалось, null — своего звука нет. */
  savedSound?: { value: TrackSound | null; scope: number }
}

export interface BlendSettings {
  timing?: BlendTiming
  type: BlendType
  lengthSec: number
  cutSec: number
  tempoTolPct: number
  keyShift: boolean
  /** Перевес 👍/👎 по видам за 60 дней (§8.6): «Авто» реже берёт вид с минусом. */
  ratings?: Partial<Record<BlendKind, number>>
}

/** Значения по умолчанию из §7.3; ключи `audio.blend_*` разбирает `settings.ts`. */
export const BLEND_DEFAULTS: BlendSettings = { type: 'auto', lengthSec: 10, cutSec: 16, tempoTolPct: 8, keyShift: true }

export interface BlendVocalSnapshot {
  /** Changes only with the current recording, synchronized evidence or alignment. */
  revision: number
  timing: VocalTiming
}

export interface BlendHost<T extends { ref: string }, D extends BlendDeck> {
  /** Время аудиоконтекста, с. */
  now(): number
  readonly backgroundClock?: AudioContext | null
  nyquist: number
  settings(): BlendSettings
  feedback?(a: BlendAnalysis, b: BlendAnalysis): Promise<PairBinding | undefined>
  feedbackRevision?(): string
  /** Готовый анализ или `null` (тогда попросить посчитать). */
  analysis(ref: string): BlendAnalysis | null
  vocals?(ref: string): BlendVocalSnapshot | undefined
  sound(ref: string): Promise<OwnSound>
  /** Загрузить трек во второй дек на паузе с позиции `startSec`; `null` — не вышло. */
  load(track: T, startSec: number): Promise<D | null>
  /** B стал текущим без `load()`; он играет уже `listenedMs`. */
  promote(deck: D, listenedMs: number, sound: OwnSound): void
  /** Фиксируем начало B один раз, до первого вызова play. */
  firstPlay?(deck: D): void
  /** Живая цель уже текущего B: пользователь мог изменить её, пока ещё звучал A. */
  targetRate?(deck: D): number | undefined
  /** Дек больше не нужен: остановить элемент (цепочку не рвать — в ней может звенеть хвост эха).
   *  `onStep` — журналу перехода: элемент остановлен (`stopped`) и цепочка приведена в покой (`released`), мс шага. */
  release(deck: D, onStep?: (step: 'stopped' | 'released', opMs: number) => void): void
  /** Выравниватель громкости не трогает деки, пока идёт переход. */
  hold(on: boolean): void
  /** Журнал перехода (docs/BLEND_DIAG.md): хост дописывает снимок обоих деков и пишет строку. Нет — не пишем. */
  event?(name: string, extra: string, info?: BlendEventInfo<T, D>): void
  /** Сведение отключено дистанционно (`remoteFlags`, docs/RELIABILITY_7.md п. 6): уже слышный B доигрывает, новый
   *  переход не начинается. Настройку пользователя это не меняет. Нет — «нет». */
  disabledRemotely?(): boolean
  /** One safe diagnostic per rejected pair/extent; no stream URL or credentials. */
  rejectedExtent?(track: T, deck: D, analysisMs: number, durationMs: number, state: string): void
}

/** Что контроллер сообщает журналу о событии: общая часть строки и участники перехода. */
export interface BlendEventInfo<T, D> {
  /** ID перехода — один на все события. */
  id: string
  /** Мс от `TRANSITION_STARTED`. */
  sinceMs: number
  /** Сколько длилась операция, о которой событие (мгновенным — 0). */
  opMs: number
  /** Какой дек плеер считает текущим до и после операции. */
  activeFrom: 'A' | 'B'
  activeTo: 'A' | 'B'
  a: T
  b: T
  deckA: D
  deckB: D | null
}

export type BlendPhase = 'idle' | 'planned' | 'prerolling' | 'running' | 'promoting' | 'fallback'

export interface Consider<T, D> {
  a: T
  b: T | null
  deckA: D
  posMs: number
  durMs: number
  enabled: boolean
  /** Своя скорость A («Для этого трека») и связан ли с ней тон. */
  rateA: number
  linkedA: boolean
  tempoTarget?: FixedTempoTarget
  /** Конкретные вхождения очереди, владелец, загрузка и настройки для действий пользователя. */
  manualScope?: string
  manualGeneration?: number
  /** Живой владелец, вхождения и дек. Возвращает поколение только пока scope актуален. */
  manualCurrent?: () => number | null
}

export const TICK_MS = 50
const HORIZON_SEC = 1
const PREROLL_SEC = 8
/** План годится, если до старта B ещё хотя бы столько. */
const MIN_LEAD_SEC = 1.5
const PLAY_LEAD_SEC = 0.15
const START_TIMEOUT_MS = 750
/** Карты уже готовы. Здесь ждём только локальный звук B и заметки о паре. */
const PLAN_INPUT_TIMEOUT_MS = 2_000
const HAVE_CURRENT_DATA = 2 // HTMLMediaElement.HAVE_CURRENT_DATA
/** На сколько тактов раньше входа B начинает играть молча (синк успевает сойтись). */
const LEAD_BARS = 2
export const MIN_TRACK_MS = 60_000
const PHASE_OK_MS = 8
export const PHASE_SEEK_MS = 120
const CORR_MIN = 0.005
const CORR_MAX = 0.02
/** Ошибка фазы, при которой поправка скорости достигает потолка, мс. */
const CORR_FULL_MS = 1000
export const CANCEL_SEC = 0.3
/** Переход оборвали раньше конца — остаток поправки громкости B уходит в 1 за это время, с. */
const GAIN_SETTLE_SEC = 2
const SHIFT_SETTLE_BARS = 8
const A_REST_SEC = 1
const DIP_SEC = 0.01
const RATE_EPS = 1e-4
/** Журнал: прогресс перехода раз в столько секунд; элемент «встал», если время файла не идёт столько мс. */
const PROGRESS_SEC = 1
const STALL_MS = 150
const STALL_EPS_SEC = 0.001
const NO_SOUND: OwnSound = { rate: 1, pitch: 0, linked: false }

const ratioOf = (semitones: number) => 2 ** (semitones / 12)
const clamp = (x: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, x))

interface Pair<T, D> {
  a: T
  b: T
  deckA: D
  anA: BlendAnalysis
  anB: BlendAnalysis
  key: string
  rateA: number
  linkedA: boolean
  manualScope?: string
  manualCurrent?: () => number | null
  soundB: OwnSound
  fixedTempo: boolean
  feedback?: PairFeedback
  plan: TransitionPlan
  curves: BlendCurves
  gainMul: number
  /** С какого такта перехода играет B. */
  bStartBar: number
}

type PairBase<T, D> = Omit<Pair<T, D>, 'plan' | 'curves' | 'gainMul' | 'bStartBar'>

/** Запланированный переход для диагностики и обучения. */
export interface NextPlan<T> {
  feedback?: PairFeedback
  from: T
  to: T
  plan: TransitionPlan
  manualScope?: string
  /** Прогноз по текущему плану, без задержек загрузки и коррекции фазы. */
  bStartAMs: number
  durationMs: number
  overlapMs: number
  rank: number
  total: number
}


/** Следим, не встал ли элемент дека (время файла не идёт, хотя он должен играть): `DECK_STALL`. */
interface Watch {
  ct: number
  since: number
  reported: boolean
}

/** Журнал одного перехода (docs/BLEND_DIAG.md). */
interface Trace<T, D> {
  id: string
  /** Часы `performance.now()` от `TRANSITION_STARTED`. */
  t0: number
  prerollAt: number
  a: T
  b: T
  deckA: D
  crossfaded: boolean
  /** Когда писали прогресс в последний раз, время аудиоконтекста, с. */
  progressAt: number
  watch: Partial<Record<'A' | 'B', Watch>>
}

interface StartAttempt {
  timer: ReturnType<typeof setTimeout>
  playResolved: boolean
  previous: number | null
  readonly began: number
  rested: boolean
}

interface Live<T, D> {
  tr: Trace<T, D>
  deckB: D | null
  bPlaying: boolean
  bStart: StartAttempt | null
  bStartedAt: number
  bClock: number
  bOrigin?: { time: number; offset: number; rate: number }
  bAdvancedAt: number
  seekCooldownUntil: number
  promoted: boolean
  promotedRate: number
  aReleased: boolean
  bar: number
  lastNow: number
  /** Снятие сдвига тона после перехода: начало, с; `null` — ещё не снимаем. */
  settleFrom: number | null
  paused: boolean
  bWasPlaying: boolean
  dipUntil: number
  /** Сведение дошло до конца (`settle`), но A ещё не отпущен: `TRANSITION_COMPLETED` (с этим extra) — после его отпускания. */
  settledExtra: string | null
}

export class BlendController<T extends { ref: string }, D extends BlendDeck> {
  phase = $state<BlendPhase>('idle')
  /** Что сейчас сводим (для кнопки и отладки). */
  current = $state.raw<{ from: T; to: T; plan: TransitionPlan } | null>(null)
  /** Что запланировано (до и во время перехода). */
  next = $state.raw<NextPlan<T> | null>(null)
  /** Последняя ошибка фазы, мс (отладка). */
  phaseErrMs = $state(0)
  /** Последний доведённый переход (B стал текущим) — его просят оценить 👍/👎. Новый объект на каждый переход. */
  done = $state.raw<{ from: T; to: T; kind: BlendKind; stat: TransitionStat; feedback?: PairFeedback } | null>(null)
  /** Переход не состоялся — обычный кроссфейд (плана нет или B не успел загрузиться): сводка для обучения (lib/telemetry.ts). */
  onFallback: ((stat: TransitionStat) => void) | null = null

  private pair: Pair<T, D> | null = null
  private live: Live<T, D> | null = null
  private preparing: { key: string; timer: ReturnType<typeof setTimeout> } | null = null
  private failed = $state<string | null>(null)
  private blockedPair = $state<string | null>(null)
  // Only for this playback of A: a failed DJ start must not immediately launch another overlap.
  private straightFallback = $state<string | null>(null)
  private noPlan = $state.raw<{ pair: string; key: string; preservePause: boolean } | null>(null)
  /** Топ планировщика для диагностики текущей пары. */
  private options: TransitionPlan[] = []
  /** Единственный явный seek «К переходу» может сохранить выбранный будущий план. */
  private previewPreference: { scope: string; key: string; generation: number; plan: TransitionPlan } | null = null
  private rejectedExtentKey: string | null = null
  private token = 0
  private cancelTick: (() => void) | null = null
  /** Отложенные освобождения дек: новый преролл выполняет их сразу, чтобы старый таймер не убил свежий B. */
  private pending = new Set<{ run: () => void; timer: ReturnType<typeof setTimeout> }>()

  constructor(private readonly host: BlendHost<T, D>) {}

  /** Переход ведёт контроллер (плееру не надо делать кроссфейд)? Зовётся на каждом `timeupdate`. */
  consider(c: Consider<T, D>): boolean {
    const pairKey = c.enabled && c.b ? `${c.a.ref}>${c.b.ref}` : null
    // The logical ref can resolve to a different file on playback or analysis.
    // Never use a short cached map as the end of a much longer active deck.
    if (c.enabled && c.b && c.durMs >= MIN_TRACK_MS && !this.live?.promoted) {
      const p = this.pair
      const anA = p?.deckA.el === c.deckA.el && p.a.ref === c.a.ref ? p.anA : this.host.analysis(c.a.ref)
      if (anA && !this.compatibleExtent(c.a, c.deckA, anA, c.durMs)) {
        if (p && this.live) this.failStart(p, this.live, 'extent_A')
        else if (p || this.preparing) this.drop()
        this.blockedPair = pairKey
        return false
      }
    }
    if (this.started()) {
      // очередь поменяли, пока B ещё не текущий: B уже не следующий — переход гасим
      if (!this.live?.promoted && c.b?.ref !== this.pair?.b.ref) {
        this.cancelWith('очередь_изменена')
        return false
      }
      return true
    }
    // отключено дистанционно, а B уже звучит (ещё до `running`): переход доигрываем, музыку не обрываем
    if (!c.enabled && this.host.disabledRemotely?.() && this.live?.bPlaying) return true
    if (this.previewPreference && (c.manualScope !== this.previewPreference.scope ||
        c.manualGeneration !== this.previewPreference.generation)) this.previewPreference = null
    if (pairKey === null || !c.b || c.durMs < MIN_TRACK_MS) {
      this.noPlan = null
      this.blockedPair = pairKey
      return this.drop()
    }
    this.blockedPair = null
    if (this.failed !== null && this.failed !== pairKey) this.failed = null
    if (this.failed === pairKey || this.straightFallback === pairKey) return false
    const settings = this.host.settings()
    // вокал нужен «Авто» и «Начать за N с» (там — чтобы назвать настоящую причину, если момент не влез)
    const vocals = settings.timing && settings.timing.mode !== 'cutLimit' ? this.host.vocals?.(c.a.ref) : undefined
    const { ratings, ...controls } = settings
    const intent = JSON.stringify([c.a.ref, c.b.ref, c.rateA, c.linkedA, controls, c.tempoTarget?.bpm]) + '|'
    // После начала загрузки B меняем стык только по команде слушателя.
    if (this.phase === 'prerolling' && this.pair?.key.startsWith(intent)) return true
    const vocalsB = settings.timing?.mode === 'auto' ? this.host.vocals?.(c.b.ref) : undefined
    const key = this.revisionKey(intent, c.a.ref, c.b.ref, ratings, vocals, vocalsB)
    if (this.noPlan?.key === key) return false
    if (this.noPlan) this.noPlan = null
    if ((this.pair && this.pair.key !== key) || (this.preparing && this.preparing.key !== key)) this.drop()
    if (this.preparing?.key === key) return true
    if (!this.pair) return this.prepare(c, key, pairKey, settings, vocals?.timing, vocalsB?.timing)
    if (this.phase === 'planned' && this.prerollDue(c.posMs)) this.preroll()
    return true
  }

  private compatibleExtent(track: T, deck: D, analysis: BlendAnalysis, fallbackDuration?: number): boolean {
    const source = deck.extent?.()
    const durationMs = source?.durationMs ?? fallbackDuration
    if (!source && durationMs === undefined) return true // host has no mounted-duration evidence
    if ((!source || source.state === 'full') && analysisMatchesPlaybackDuration(analysis.durationMs, durationMs ?? 0)) return true
    const state = source && source.state !== 'full' ? source.state : 'mismatch'
    const key = JSON.stringify([track.ref, state, Math.round(analysis.durationMs), Math.round(durationMs ?? 0)])
    if (key !== this.rejectedExtentKey) {
      this.rejectedExtentKey = key
      this.host.rejectedExtent?.(track, deck, analysis.durationMs, durationMs ?? 0, state)
    }
    return false
  }

  private revisionKey(intent: string, a: string, b: string, ratings: BlendSettings['ratings'],
      vocals: BlendVocalSnapshot | undefined, vocalsB: BlendVocalSnapshot | undefined): string {
    return intent + JSON.stringify([vocals?.revision, vocalsB?.revision, ratings, this.host.feedbackRevision?.(),
      this.host.analysis(a)?.version, this.host.analysis(b)?.version])
  }

  /** Пауза: деки и часы перехода стоят. */
  pause() {
    const live = this.live
    if (!live || live.paused || live.settleFrom !== null) return
    live.paused = true
    this.stopTimer()
    // дек уже передан, а A ещё звучит (хвост «Эха» или 300 мс до отпускания): на паузе он тянет поток почти без звука — отпускаем
    if (live.promoted && !live.aReleased) {
      const { deckA, curves } = this.pair!
      this.releaseA(live, deckA)
      setDeck(deckA.chain, curves.rest, this.host.now())
    }
    if (live.bPlaying) {
      const now = this.host.now()
      if (live.bStart) this.restDuringWait(this.pair!, live, live.bStart, now)
      else this.freeze(now)
    }
    const hadPendingStart = !!live.bStart
    this.clearStart(live)
    live.bAdvancedAt = -Infinity
    live.bWasPlaying = live.bPlaying && !!live.deckB && !live.promoted
    if (hadPendingStart || live.bWasPlaying) live.deckB?.el.pause()
  }

  resume() {
    const live = this.live
    if (!live?.paused) return
    live.paused = false
    live.lastNow = this.host.now()
    live.tr.watch = {}
    const deckB = live.deckB
    if (live.bWasPlaying && deckB) this.requestPlay(this.pair!, live, deckB)
    this.loop()
  }

  /** Перемотка, «Предыдущий», клик, новая очередь (§6.4). */
  cancel() {
    this.noPlan = null
    this.blockedPair = null
    this.cancelWith('отмена')
  }

  /** `reason` — для журнала перехода (`TRANSITION_FAILED`). */
  private cancelWith(reason: string) {
    const { pair, live } = this
    if (!pair || !live) return this.reset()
    // переход уже свёрнут, идёт только снятие сдвига тона — B и так текущий, трогать нечего
    if (live.settleFrom !== null) return
    if (live.promoted) return this.wrapUp(CANCEL_SEC)
    this.emit(live, 'TRANSITION_FAILED', `reason=${reason} bar=${live.bar.toFixed(2)} b_playing=${live.bPlaying ? 1 : 0}`)
    const t = this.host.now()
    const deckB = live.deckB
    if (deckB) {
      rampDeck(deckB.chain, { gain: 0 }, t, CANCEL_SEC)
      this.later(CANCEL_SEC, () => this.host.release(deckB))
    }
    rampDeck(pair.deckA.chain, pair.curves.rest, t, CANCEL_SEC)
    setRate(pair.deckA.el, pair.rateA)
    this.reset()
  }

  /**
   * «Следующий» или конец A: B уже играет — он сразу текущий. `false` — листать как обычно: B не играет
   * или уже текущий (тогда «Следующий» — про трек после B, его `load()` зовёт `abort()`).
   */
  finishNow(): boolean {
    const live = this.live
    if (live?.promoted) return false
    const p = this.pair
    if (p && live?.deckB && !this.compatibleExtent(p.b, live.deckB, p.anB)) {
      this.failStart(p, live, 'extent_B')
      return false
    }
    if (!live?.bPlaying || live.paused || live.bStart || !this.advancing(live, live.deckB!, this.host.now())) {
      this.cancel()
      return false
    }
    this.promote()
    this.wrapUp(CANCEL_SEC)
    return true
  }

  /** Плеер грузит другой трек: переход бросить сразу, без хвостов (новый трек играет с чистой цепочки). */
  abort() {
    this.rejectedExtentKey = null
    this.failed = null // a fresh playback must retry a transient preroll failure
    this.blockedPair = null
    this.noPlan = null
    this.straightFallback = null
    const { pair, live } = this
    if (!pair || !live?.promoted) return this.cancelWith('прервано')
    const t = this.host.now()
    this.releaseA(live, pair.deckA)
    setDeck(pair.deckA.chain, pair.curves.rest, t)
    const deckB = live.deckB!
    setDeck(deckB.chain, pair.curves.rest, t)
    void deckB.chain.setShift(1)
    this.emit(live, 'TRANSITION_COMPLETED', 'aborted=1', { active: ['B', 'B'] })
    this.reset()
  }

  /** Ошибка у одного из дек. `true` — разобрались сами, плееру молчать. */
  onDeckError(el: MediaLike): boolean {
    const { pair, live } = this
    if (!pair || !live) return false
    if (live.deckB?.el === el && !live.promoted) {
      this.failStart(pair, live, 'ошибка_B')
      return true
    }
    if (pair.deckA.el === el && live.promoted) {
      this.releaseA(live, pair.deckA)
      return true
    }
    return false
  }

  /** Переход уже звучит (дальше его не отменяет выключение сведения, §6.4). */
  started(): boolean {
    return this.phase === 'running' || this.phase === 'promoting'
  }

  private prepare(c: Consider<T, D>, key: string, pairKey: string, settings: BlendSettings, vocalsA?: VocalTiming, vocalsB?: VocalTiming): boolean {
    const b = c.b!
    const anA = this.host.analysis(c.a.ref)
    const anB = this.host.analysis(b.ref)
    if (!anA || !anB || !this.compatibleExtent(c.a, c.deckA, anA, c.durMs)) return false
    const noPlan = () => {
      const pause = settings.type === 'auto' && settings.timing?.mode === 'auto' ? protectedPauseEnd(anA) : undefined
      // Максимум 12 с кроссфейда и один шаг timeupdate до начала.
      this.noPlan = { pair: pairKey, key, preservePause: pause !== undefined && anA.durationMs - pause <= 12_300 * c.rateA }
      this.onFallback?.(statOf(null, anA, anB))
    }
    let resolvedSound: OwnSound | undefined
    const finish = (soundB: OwnSound | undefined, binding?: PairBinding) => {
      if (this.preparing !== pending) return
      clearTimeout(pending.timer)
      this.preparing = null
      if (!soundB) return noPlan()
      if (!this.compatibleExtent(c.a, c.deckA, anA, c.durMs)) {
        this.blockedPair = pairKey
        return
      }
      const pair = this.choose({ ...c, b }, key, anA, anB, soundB, settings, vocalsA, vocalsB, binding?.current() ? binding : undefined)
      this.setPair(pair)
      if (pair) this.phase = 'planned'
      else noPlan()
    }
    // Заметка о паре необязательна. Если звук B уже готов, успеваем запланировать без неё.
    const pending = { key, timer: setTimeout(() => finish(resolvedSound), PLAN_INPUT_TIMEOUT_MS) }
    this.preparing = pending
    const sound = this.host.sound(b.ref).catch(() => NO_SOUND).then(value => {
      resolvedSound = value
      return value
    })
    void Promise.all([sound, this.host.feedback?.(anA, anB).catch(() => undefined)])
      .then(([soundB, binding]) => finish(soundB, binding))
    return true
  }

  /** Лучший план со стартом B впереди (§7.1) с учётом оценок пары. */
  private choose(
    c: Consider<T, D> & { b: T }, key: string, anA: BlendAnalysis, anB: BlendAnalysis,
    soundB: OwnSound, settings: BlendSettings, vocalsA?: VocalTiming, vocalsB?: VocalTiming, binding?: PairBinding,
  ) {
    if (c.tempoTarget) {
      const rate = fixedTempoRate(c.tempoTarget, anB)
      if (rate === undefined) return null
      soundB = { ...soundB, rate, linked: false, pitch: pitchAtUserRate(soundB.linked, soundB.rate, soundB.pitch) }
    }
    const input = {
      ...settings, vocalsA, vocalsB, heldTempo: !!c.tempoTarget,
      rateA: c.rateA,
      rateB: soundB.rate,
      linkedA: c.linkedA,
      linkedB: soundB.linked,
    }
    const position = Math.max(c.posMs, c.deckA.el.currentTime * 1000)
    const playable = (plan: TransitionPlan) => ahead(plan, anA, anB, position, c.rateA)
    let plans = planTransitions(anA, anB, input)
    let fits = plans.filter(playable)
    if (!fits.length && input.timing && input.timing.mode !== 'cutLimit') {
      // After a seek or a newly loaded text, the preferred window may already be behind us.
      plans = planTransitions(anA, anB, { ...input, timing: { mode: 'cutLimit' } })
      if (input.type === 'auto' && input.timing.mode === 'auto') {
        const pause = protectedPauseEnd(anA)
        if (pause !== undefined) plans = plans.filter(p => p.outMs >= pause)
      }
      fits = plans.filter(playable)
    }
    this.options = plans
    const pref = this.previewPreference
    this.previewPreference = null
    const want = pref && pref.scope === c.manualScope && pref.key === key && pref.generation === c.manualGeneration &&
      c.manualCurrent?.() === pref.generation && !c.tempoTarget && this.manualKey(c.a.ref, c.b.ref, c.rateA, c.linkedA) === key
      ? fits.find(plan => sameMoment(plan, pref.plan)) : undefined
    const baseline = fits[0]
    if (!baseline) return null
    const learn = !want && !c.tempoTarget && settings.type === 'auto'
    const plan = learn && binding?.note ? preferForPair(fits, binding.note, anA, anB, candidate =>
      plannedWallMs(candidate, candidate.inAtBar, curvesFor(candidate, this.host.nyquist).promoteBar, false))
      : want ?? baseline
    const feedback = binding && { binding, plan }
    return this.build({ a: c.a, b: c.b, deckA: c.deckA, anA, anB, key, rateA: c.rateA, linkedA: c.linkedA,
      manualScope: c.manualScope, manualCurrent: c.manualCurrent, soundB, fixedTempo: !!c.tempoTarget, feedback }, plan)
  }

  private build(base: PairBase<T, D>, plan: TransitionPlan): Pair<T, D> {
    const curves = curvesFor(plan, this.host.nyquist)
    return { ...base, plan, curves, gainMul: 10 ** (plan.gainDb / 20), bStartBar: startBar(plan, base.anB) }
  }

  private setPair(pair: Pair<T, D> | null) {
    this.pair = pair
    this.next = pair && {
      feedback: pair.feedback,
      from: pair.a,
      to: pair.b,
      plan: pair.plan,
      manualScope: pair.manualScope,
      bStartAMs: pair.plan.outMs + pair.bStartBar * barMs(pair.anA),
      durationMs: plannedWallMs(pair.plan, Math.min(0, pair.bStartBar), pair.curves.endBar, pair.fixedTempo),
      overlapMs: plannedWallMs(pair.plan, Math.max(0, pair.plan.inAtBar), pair.curves.promoteBar, pair.fixedTempo),
      rank: this.options.indexOf(pair.plan) + 1,
      total: this.options.length,
    }
  }

  /** Снимок кнопки не даёт полномочий менять дек, другую пару или начатый преролл. */
  private futurePair(expected: NextPlan<T>, scope: string): Pair<T, D> | null {
    const p = this.pair
    if (!p || this.next !== expected || !scope || p.manualScope !== scope || this.phase !== 'planned' ||
        this.live || this.preparing || p.manualCurrent?.() == null || p.fixedTempo || this.host.disabledRemotely?.() ||
        p.deckA.el.paused || p.deckA.el.seeking || p.deckA.el.readyState < HAVE_CURRENT_DATA ||
        !Number.isFinite(p.deckA.el.playbackRate) || Math.abs(p.deckA.el.playbackRate - p.rateA) > RATE_EPS) return null
    if (!this.beforePreroll(p.plan, p)) return null
    return this.manualKey(p.a.ref, p.b.ref, p.rateA, p.linkedA) === p.key ? p : null
  }

  private manualKey(a: string, b: string, rateA: number, linkedA: boolean): string {
    const { ratings, ...controls } = this.host.settings()
    const intent = JSON.stringify([a, b, rateA, linkedA, controls, null]) + '|'
    const vocals = controls.timing && controls.timing.mode !== 'cutLimit' ? this.host.vocals?.(a) : undefined
    const vocalsB = controls.timing?.mode === 'auto' ? this.host.vocals?.(b) : undefined
    return this.revisionKey(intent, a, b, ratings, vocals, vocalsB)
  }

  private beforePreroll(plan: TransitionPlan, p: Pair<T, D>): boolean {
    const pos = p.deckA.el.currentTime * 1000
    const start = plan.outMs + startBar(plan, p.anB) * barMs(p.anA)
    return Number.isFinite(pos) && pos < start - PREROLL_SEC * 1000 * p.rateA
  }

  private alternate(p: Pair<T, D>): TransitionPlan | undefined {
    const from = this.options.indexOf(p.plan)
    if (from < 0) return
    for (let k = 1; k < this.options.length; k++) {
      const plan = this.options[(from + k) % this.options.length]
      if (!sameMoment(plan, p.plan) && this.beforePreroll(plan, p)) return plan
    }
  }

  canAnother(expected: NextPlan<T>, scope: string): boolean {
    const p = this.futurePair(expected, scope)
    return !!p && !!this.alternate(p)
  }

  /** Выбрать другой готовый момент до преролла; звук, деки и позиция не меняются. */
  another(expected: NextPlan<T>, scope: string): boolean {
    const p = this.futurePair(expected, scope)
    if (!p) return false
    const plan = this.alternate(p)
    if (!plan) return false
    const feedback = p.feedback?.binding.current() ? { binding: p.feedback.binding, plan } : undefined
    this.setPair(this.build({ ...p, feedback }, plan))
    return true
  }

  /** Перемотка к 8 секундам до фактического старта B, а не до номинального выхода A. */
  previewAtMs(expected: NextPlan<T>, scope: string): number | null {
    const p = this.futurePair(expected, scope)
    if (!p) return null
    return Math.max(0, p.plan.outMs + p.bStartBar * barMs(p.anA) - PREROLL_SEC * 1000 * p.rateA)
  }

  /** Используется только при подтверждённой перемотке этой же пары по кнопке. */
  cancelForPreview(expected: NextPlan<T>, scope: string, nextGeneration: number): boolean {
    const p = this.futurePair(expected, scope)
    if (!p) return false
    const pref = { scope, key: p.key, generation: nextGeneration, plan: p.plan }
    this.cancel()
    this.previewPreference = pref
    return true
  }

  rankedPlans() { return this.next ? this.options.slice(0, 3) : [] }

  /** Не удалось подготовить сведение для пары. */
  failedFor(a: string, b: string): boolean {
    const key = `${a}>${b}`
    return this.failed === key || this.blockedPair === key || this.noPlan?.pair === key || this.needsStraightHandoff(a, b)
  }

  /** A plays out; player takes the existing ordinary `ended` → `next` path. */
  needsStraightHandoff(a: string, b: string): boolean {
    return this.straightReason(a, b) !== null
  }

  straightReason(a: string, b: string): 'pause' | 'output' | null {
    const key = a + '>' + b
    if (this.noPlan?.pair === key && this.noPlan.preservePause) return 'pause'
    return this.straightFallback === key ? 'output' : null
  }

  private prerollDue(posMs: number): boolean {
    const p = this.pair!
    return posMs >= p.plan.outMs + p.bStartBar * barMs(p.anA) - PREROLL_SEC * 1000 * p.rateA
  }

  private preroll() {
    const p = this.pair!
    this.flush()
    this.phase = 'prerolling'
    this.current = { from: p.a, to: p.b, plan: p.plan }
    const tr: Trace<T, D> = {
      id: newTraceId(),
      t0: performance.now(),
      prerollAt: performance.now(),
      a: p.a,
      b: p.b,
      deckA: p.deckA,
      crossfaded: false,
      progressAt: -Infinity,
      watch: {},
    }
    this.live = {
      tr,
      deckB: null,
      bPlaying: false,
      bStart: null,
      bStartedAt: 0,
      bClock: 0,
      bAdvancedAt: -Infinity,
      seekCooldownUntil: 0,
      promoted: false,
      promotedRate: 1,
      aReleased: false,
      bar: this.barOfA(),
      lastNow: this.host.now(),
      settleFrom: null,
      paused: false,
      bWasPlaying: false,
      dipUntil: 0,
      settledExtra: null,
    }
    this.host.hold(true)
    this.emit(this.live, 'TRANSITION_STARTED', `${this.planInfo(p)} shift=${p.plan.shift}`)
    this.emit(this.live, 'TRANSITION_PREROLL_STARTED', `start_sec=${(expectedB(p.plan, p.anB, p.bStartBar) / 1000).toFixed(2)}`)
    const token = this.token
    void this.host.load(p.b, expectedB(p.plan, p.anB, p.bStartBar) / 1000).then(
      (deck) => this.loaded(token, deck),
      () => this.loaded(token, null),
    )
    this.loop()
  }

  private loaded(token: number, deck: D | null) {
    const p = this.pair
    const live = this.live
    if (token !== this.token || !p || !live) {
      if (deck) this.host.release(deck)
      return
    }
    if (deck && !this.compatibleExtent(p.b, deck, p.anB)) {
      live.deckB = deck
      this.emit(live, 'TRANSITION_PREROLL_COMPLETED', 'ok=0 reason=extent_B', { op: performance.now() - live.tr.prerollAt })
      this.failStart(p, live, 'extent_B')
      return
    }
    if (!deck || live.bar > p.bStartBar) {
      // не успел к старту — обычный кроссфейд (§6.2)
      const reason = deck ? 'поздняя_загрузка' : 'загрузка_B_не_вышла'
      this.emit(live, 'TRANSITION_PREROLL_COMPLETED', `ok=0 reason=${reason}`, { op: performance.now() - live.tr.prerollAt })
      this.emit(live, 'TRANSITION_FAILED', `reason=${reason} bar=${live.bar.toFixed(2)} start_bar=${p.bStartBar.toFixed(2)}`)
      if (deck) this.host.release(deck)
      this.failed = `${p.a.ref}>${p.b.ref}`
      this.reset()
      this.phase = 'fallback'
      this.onFallback?.(statOf(p.plan, p.anA, p.anB))
      return
    }
    live.deckB = deck
    const t = this.host.now()
    setDeck(deck.chain, { ...deckValues(p.curves, 'b', p.bStartBar, p.gainMul), gain: 0 }, t)
    deck.el.preservesPitch = !p.soundB.linked
    setRate(deck.el, this.rateB(Math.max(0, p.bStartBar)))
    void deck.chain.setUserPitch(p.soundB.linked ? 1 : ratioOf(p.soundB.pitch))
    void deck.chain.setShift(ratioOf(p.plan.shift))
    if (p.curves.a.echoSend) {
      const chain = p.deckA.chain
      if (chain.prepareEcho) chain.prepareEcho(p.curves.echoDelaySec, t)
      else chain.delay.delayTime.setValueAtTime(p.curves.echoDelaySec, t)
    }
    this.emit(live, 'TRANSITION_PREROLL_COMPLETED', 'ok=1', { op: performance.now() - live.tr.prerollAt })
  }

  private loop() {
    this.stopTimer()
    this.cancelTick = scheduleBlendTick(() => {
      this.cancelTick = null
      this.tick()
      if (this.live && !this.live.paused) this.loop()
    }, TICK_MS, this.host.backgroundClock)
  }

  private stopTimer() {
    this.cancelTick?.()
    this.cancelTick = null
  }

  private tick() {
    const { pair: p, live } = this
    if (!p || !live) return
    const now = this.host.now()
    if (live.settleFrom !== null) return this.settle(now)
    if (!live.promoted && !this.compatibleExtent(p.a, p.deckA, p.anA)) return this.failStart(p, live, 'extent_A')
    if (!live.promoted && live.deckB && !this.compatibleExtent(p.b, live.deckB, p.anB)) return this.failStart(p, live, 'extent_B')
    const secPerBar = this.advance(now)
    const deckB = live.deckB
    if (!deckB) return
    let join = false
    if (!live.promoted) {
      if (!live.bPlaying && !live.bStart) {
        const delay = deckB.startDelay ?? 0
        if ((p.bStartBar - live.bar) * secPerBar <= PLAY_LEAD_SEC + delay) {
          this.startB(p, live, deckB, delay, secPerBar)
        }
      }
      const attempt = live.bStart
      const recovering = live.bPlaying
      if (attempt) {
        join = recovering || live.bar > 0
        if (!this.confirmStart(live, deckB, now)) {
          if (live.bPlaying) {
            // Short phase correction keeps its normal dip; if the transport stays quiet, restore A.
            if (!attempt.rested && (now - attempt.began) * 1000 >= STALL_MS) this.restDuringWait(p, live, attempt, now)
            this.watch(live, now, false)
          }
          return
        }
      } else if (live.bPlaying && !this.advancing(live, deckB, now)) {
        const recovering = this.armStart(p, live)
        recovering.playResolved = true // no new play(), but its media clock must prove progress again
        this.restDuringWait(p, live, recovering, now)
        this.watch(live, now, false)
        return
      } else if (!live.bPlaying) return
      this.syncA(live.bar)
      if ((!attempt || recovering) && this.syncB(deckB, now, secPerBar)) return // sync may issue a new seek on the promotion tick
    }
    if (this.phase === 'prerolling' && live.bar >= Math.min(0, p.bStartBar)) this.phase = 'running'
    this.schedule(now, secPerBar, join ? TICK_MS / 1000 : 0)
    this.watch(live, now)
    if (live.bPlaying && !live.promoted && live.bar >= p.curves.promoteBar) this.promote()
    if (live.promoted && live.bar >= p.curves.endBar) this.wrapUp(A_REST_SEC)
    else if (live.promoted && p.curves.endBar > p.curves.promoteBar) {
      // «Эхо» и «На дроп»: после передачи B в миксе ещё слышен хвост A.
      const duration = p.curves.endBar - p.curves.promoteBar
      const elapsed = live.bar - p.curves.promoteBar
      setRate(deckB.el, glideRate(live.promotedRate, this.targetRate(deckB), elapsed, duration))
    }
  }

  /** Журнал хода перехода: начало сведения громкостей и раз в секунду прогресс. */
  private progress(live: Live<T, D>, now: number) {
    const p = this.pair!
    const tr = live.tr
    if (!live.bPlaying || live.promoted || live.bar < 0) return
    if (!tr.crossfaded) {
      tr.crossfaded = true
      this.emit(live, 'TRANSITION_CROSSFADE_STARTED', `bar=${live.bar.toFixed(2)}`)
    }
    if (now - tr.progressAt < PROGRESS_SEC) return
    tr.progressAt = now
    const gainA = deckValues(p.curves, 'a', live.bar, p.gainMul).gain
    const gainB = deckValues(p.curves, 'b', live.bar, p.gainMul).gain
    const phase = p.plan.sync ? ` phase_ms=${this.phaseErrMs.toFixed(1)}` : ''
    this.emit(
      live,
      'TRANSITION_CROSSFADE_PROGRESS',
      `bar=${live.bar.toFixed(2)} progress=${clamp(live.bar / Math.max(1e-6, p.curves.endBar), 0, 1).toFixed(2)} gainA=${gainA.toFixed(2)} gainB=${gainB.toFixed(2)}${phase}`,
    )
  }

  /** `DECK_STALL`: элемент играет (не на паузе), а его время стоит ≥150 мс. Считаем по тикам, а не по `playing`. */
  private watch(live: Live<T, D>, now: number, proceeding = true) {
    if (proceeding) this.progress(live, now)
    const p = this.pair!
    this.watchDeck(live, 'A', live.aReleased ? null : p.deckA.el, now)
    this.watchDeck(live, 'B', live.bPlaying ? (live.deckB?.el ?? null) : null, now)
  }

  private watchDeck(live: Live<T, D>, key: 'A' | 'B', el: MediaLike | null, now: number) {
    const watch = live.tr.watch
    const w = watch[key]
    if (!el || el.paused) {
      delete watch[key]
      return
    }
    const ct = key === 'B' ? this.positionB(live, el, now) : el.currentTime
    if (!w || Math.abs(ct - w.ct) > STALL_EPS_SEC) {
      if (w?.reported) this.stall(live, key, el, (now - w.since) * 1000, false)
      watch[key] = { ct, since: now, reported: false }
      return
    }
    const ms = (now - w.since) * 1000
    if (ms >= STALL_MS && !w.reported) {
      w.reported = true
      this.stall(live, key, el, ms, true)
    }
  }

  private stall(live: Live<T, D>, key: 'A' | 'B', el: MediaLike, ms: number, ongoing: boolean) {
    this.emit(live, 'DECK_STALL', `deck=${key} ms=${Math.round(ms)} rate=${el.playbackRate.toFixed(3)}${ongoing ? ' ongoing=1' : ''}`)
  }

  /** Такт перехода сейчас и секунд на такт: до промоута — по позиции A, после — по часам. */
  private advance(now: number): number {
    const p = this.pair!
    const live = this.live!
    if (!live.promoted) {
      live.bar = this.barOfA()
      live.lastNow = now
      return barMs(p.anA) / 1000 / (p.deckA.el.playbackRate || 1)
    }
    const secPerBar = 240 / (tempoAt(p.plan, live.bar) ?? p.plan.tempoA)
    live.bar += (now - live.lastNow) / secPerBar
    live.lastNow = now
    return secPerBar
  }

  private barOfA(): number {
    const p = this.pair!
    return (p.deckA.el.currentTime * 1000 - p.plan.outMs) / barMs(p.anA)
  }

  private syncA(bar: number) {
    const p = this.pair!
    if (p.fixedTempo) return
    const tempo = tempoAt(p.plan, bar)
    if (tempo !== null) setRate(p.deckA.el, tempo / p.anA.bpm)
  }

  /** Своя скорость B на такте: с синком — общий темп в его сетке, без — собственная. */
  private rateB(bar: number): number {
    const p = this.pair!
    if (p.fixedTempo) return p.soundB.rate
    const tempo = tempoAt(p.plan, bar)
    return tempo === null ? p.soundB.rate : (tempo * p.plan.beatRatio) / p.anB.bpm
  }

  /** B стартует чуть раньше своего такта, сразу с позиции под текущий такт; до начала файла — ждём тик. */
  private startB(p: Pair<T, D>, live: Live<T, D>, deck: D, delay: number, secPerBar: number) {
    const atMs = expectedB(p.plan, p.anB, live.bar + delay / secPerBar)
    if (atMs >= 0) {
      this.host.firstPlay?.(deck)
      this.requestPlay(p, live, deck, atMs / 1000)
    }
  }

  private armStart(p: Pair<T, D>, live: Live<T, D>): StartAttempt {
    this.clearStart(live)
    live.bOrigin = undefined
    live.bAdvancedAt = -Infinity
    const attempt: StartAttempt = {
      timer: setTimeout(() => {
        if (this.live === live && live.bStart === attempt) this.failStart(p, live, live.bPlaying ? 'потеря_хода_B' : 'таймаут_старта_B')
      }, START_TIMEOUT_MS),
      playResolved: false,
      previous: null,
      began: this.host.now(),
      rested: false,
    }
    live.bStart = attempt
    return attempt
  }

  private requestPlay(p: Pair<T, D>, live: Live<T, D>, deck: D, atSec?: number) {
    const attempt = this.armStart(p, live)
    const current = () => this.live === live && live.bStart === attempt
    const reject = () => { if (current()) this.failStart(p, live, 'ошибка_старта_B') }
    try {
      if (atSec !== undefined) {
        deck.el.currentTime = atSec
        if (deck.startDelay) live.bOrigin = { time: attempt.began + deck.startDelay, offset: atSec, rate: deck.el.playbackRate }
      }
      void deck.el.play().then(() => { if (current()) attempt.playResolved = true }, reject)
    } catch {
      reject()
    }
  }

  private mediaReady(el: MediaLike): boolean {
    return !el.paused && !el.seeking && el.readyState >= HAVE_CURRENT_DATA && Number.isFinite(el.currentTime)
  }

  /** В начале прямого файла WebKit может показать накопленный буфер раньше звука.
   * Ограничиваем этот скачок часами графа. Никогда не продвигаемся дальше самого файла. */
  private positionB(live: Live<T, D>, el: MediaLike, now: number): number {
    const origin = live.bOrigin
    if (!origin || now - origin.time >= 0.6) return el.currentTime
    const rendered = origin.offset + Math.max(0, now - origin.time) * origin.rate
    return Math.min(rendered, el.currentTime)
  }

  /** Fresh for this seek/play generation, including when a manual or natural next occurs between ticks. */
  private advancing(live: Live<T, D>, deck: D, now: number): boolean {
    const el = deck.el
    const ct = this.positionB(live, el, now)
    if (!this.mediaReady(el) || ct < live.bClock - STALL_EPS_SEC) return false
    if (ct - live.bClock > STALL_EPS_SEC) {
      live.bClock = ct
      live.bAdvancedAt = now
    }
    return (now - live.bAdvancedAt) * 1000 < STALL_MS
  }

  private restDuringWait(p: Pair<T, D>, live: Live<T, D>, attempt: StartAttempt, now: number) {
    attempt.rested = true
    rampDeck(p.deckA.chain, p.curves.rest, now, TICK_MS / 1000)
    if (live.deckB) rampDeck(live.deckB.chain, { gain: 0 }, now, TICK_MS / 1000)
  }

  /** Settle the final seek, then observe two transport samples. A single position jump or play() call is not a start. */
  private confirmStart(live: Live<T, D>, deck: D, now: number): boolean {
    const start = live.bStart
    if (!start?.playResolved) return false
    const el = deck.el
    if (!this.mediaReady(el)) {
      start.previous = null
      return false
    }
    const prev = start.previous
    if (prev === null || el.currentTime < prev - STALL_EPS_SEC) {
      start.previous = el.currentTime
      return false
    }
    if (el.currentTime - prev <= STALL_EPS_SEC || (live.bOrigin && now < live.bOrigin.time)) return false
    this.clearStart(live)
    live.bClock = this.positionB(live, el, now)
    live.bAdvancedAt = now
    if (!live.bPlaying) {
      live.bPlaying = true
      live.bStartedAt = now
      this.emit(live, 'TRANSITION_SECOND_DECK_STARTED', `at_ms=${Math.round(el.currentTime * 1000)} bar=${live.bar.toFixed(2)}`)
    } else {
      live.seekCooldownUntil = now + STALL_MS / 1000
    }
    return true
  }

  private clearStart(live: Live<T, D>) {
    if (live.bStart) clearTimeout(live.bStart.timer)
    live.bStart = null
  }

  /** Never call next() here: only the player's normal completion or an explicit action advances the queue. */
  private failStart(p: Pair<T, D>, live: Live<T, D>, reason: string) {
    this.emit(live, 'TRANSITION_FAILED', `reason=${reason} bar=${live.bar.toFixed(2)}`)
    this.straightFallback = `${p.a.ref}>${p.b.ref}`
    const deck = live.deckB
    if (live.bPlaying) {
      rampDeck(p.deckA.chain, p.curves.rest, this.host.now(), TICK_MS / 1000)
      setRate(p.deckA.el, p.rateA)
      if (deck) {
        rampDeck(deck.chain, { gain: 0 }, this.host.now(), TICK_MS / 1000)
        this.later(TICK_MS / 1000, () => this.host.release(deck))
      }
    }
    this.reset()
    if (!live.bPlaying && deck) this.host.release(deck)
    this.phase = 'fallback'
    this.onFallback?.(statOf(p.plan, p.anA, p.anB))
  }

  /** Фаза B к сетке A (§6.3): мелкая ошибка — поправка скорости, большая — перемотка за 10 мс тишины. */
  private syncB(deck: D, now: number, secPerBar: number) {
    const p = this.pair!
    const live = this.live!
    const base = this.rateB(live.bar)
    if (!p.plan.sync) {
      setRate(deck.el, base)
      return false
    }
    const wantMs = expectedB(p.plan, p.anB, live.bar)
    const errMs = (this.positionB(live, deck.el, now) * 1000 - wantMs) / (deck.el.playbackRate || 1)
    this.phaseErrMs = errMs
    // Фазовая поправка нужна в миксе, а не для сольного B. У края перекрытия её вклад плавно исчезает.
    const remain = Math.max(0, p.curves.promoteBar - live.bar) * secPerBar
    const progress = clamp(remain * 1000 / GLIDE_MS, 0, 1)
    const weight = progress * progress * (3 - 2 * progress)
    if (Math.abs(errMs) > PHASE_SEEK_MS && wantMs >= 0 && now >= live.seekCooldownUntil) {
      this.armStart(p, live).playResolved = true
      rampDeck(deck.chain, { gain: 0 }, now, DIP_SEC)
      try {
        deck.el.currentTime = (wantMs + base * DIP_SEC * 1000) / 1000
      } catch {
        this.failStart(p, live, 'ошибка_перемотки_B')
        return true
      }
      // своя перемотка не прерывает остановку времени: если дек стоит, после неё он стоит и дальше
      const w = live.tr.watch.B
      if (w) w.ct = deck.el.currentTime
      live.dipUntil = now + 2 * DIP_SEC
      setRate(deck.el, base)
      return true
    }
    if (Math.abs(errMs) <= PHASE_OK_MS) setRate(deck.el, base)
    else {
      const corr = clamp(errMs / CORR_FULL_MS, -CORR_MAX, CORR_MAX)
      setRate(deck.el, base * (1 - Math.sign(corr) * Math.max(CORR_MIN, Math.abs(corr)) * weight))
    }
    return false
  }

  private schedule(now: number, secPerBar: number, entrySec: number) {
    const p = this.pair!
    const live = this.live!
    const span = { bar: live.bar, t0: now, secPerBar, horizonSec: HORIZON_SEC }
    if (!live.aReleased && live.bar + HORIZON_SEC / secPerBar >= 0) scheduleDeck(p.deckA.chain, p.curves, 'a', span, p.gainMul, entrySec)
    if (live.deckB && now >= live.dipUntil) scheduleDeck(live.deckB.chain, p.curves, 'b', span, p.gainMul, entrySec)
  }

  /** B стал текущим: плеер принимает играющий дек; A догорает по кривой. Обычно A отпускается через 300 мс,
   *  а у «Эха» хвост A ещё звучит (`promoteBar < endBar`) — его отпустит `wrapUp` после рампы громкости в 0. */
  private promote() {
    const live = this.live!
    const p = this.pair!
    const deckA = p.deckA
    this.emit(live, 'TRANSITION_PROMOTING_STARTED', `bar=${live.bar.toFixed(2)} promote_bar=${p.curves.promoteBar.toFixed(2)} end_bar=${p.curves.endBar.toFixed(2)}`)
    this.emit(live, 'PROMOTE_STARTED', `listened_ms=${Math.round((this.host.now() - live.bStartedAt) * 1000)}`)
    live.promoted = true
    live.promotedRate = live.deckB!.el.playbackRate
    this.phase = 'promoting'
    this.done = { feedback: p.feedback, from: p.a, to: p.b, kind: p.plan.kind, stat: statOf(p.plan, p.anA, p.anB) }
    // B уже звучит: снимок до передачи показывает, в каком виде дек уходит плееру
    this.emit(live, 'PROMOTE_NEW_DECK_ACTIVATED', '', { active: ['A', 'A'] })
    const t0 = performance.now()
    this.host.promote(live.deckB!, (this.host.now() - live.bStartedAt) * 1000, p.soundB)
    this.emit(live, 'PROMOTE_PRIMARY_DECK_SWITCHED', '', { op: performance.now() - t0, active: ['A', 'B'] })
    if (p.curves.promoteBar < p.curves.endBar) return
    this.later(CANCEL_SEC, () => this.releaseA(live, deckA))
  }

  private releaseA(live: Live<T, D>, deckA: D) {
    if (live.aReleased) return
    live.aReleased = true
    const promoted = live.promoted
    const step = (what: 'stopped' | 'released', op: number) =>
      this.emit(live, what === 'stopped' ? 'PROMOTE_OLD_DECK_STOPPED' : 'PROMOTE_OLD_DECK_RELEASED', '', { op })
    this.host.release(deckA, promoted ? step : undefined)
    if (promoted) this.emit(live, 'PROMOTE_COMPLETED', '')
    // сведение уже доиграло (settle), ждали только отпускания A
    if (promoted && live.settledExtra !== null) this.emit(live, 'TRANSITION_COMPLETED', live.settledExtra, { active: ['B', 'B'] })
  }

  private targetRate(deck: D): number {
    return this.host.targetRate?.(deck) ?? this.pair!.soundB.rate
  }

  /** Конец автоматизации: B уже на своей скорости, цепочки в нейтраль, затем снимаем сдвиг тона. */
  private wrapUp(sec: number) {
    const p = this.pair!
    const live = this.live!
    const deckB = live.deckB!
    const t = this.host.now()
    rampDeck(p.deckA.chain, { gain: 0 }, t, sec)
    this.later(sec, () => {
      this.releaseA(live, p.deckA)
      setDeck(p.deckA.chain, p.curves.rest, this.host.now())
    })
    // к концу перехода поправка громкости уже 1 (`trimAt`); оборвали раньше — остаток уходит плавно
    const trim = trimAt(p.curves, 'b', live.bar, p.gainMul)
    rampDeck(deckB.chain, { ...p.curves.rest, gain: trim }, t, sec)
    if (trim !== 1) deckB.chain.gain.gain.linearRampToValueAtTime(1, t + sec + GAIN_SETTLE_SEC)
    // На штатном конце остаётся только погрешность последнего тика. При раннем «Следующем» или новой
    // ручной скорости применяем актуальную цель здесь, а не оставляем коэффициент на сольном B.
    const target = this.targetRate(deckB)
    if (deckB.el.playbackRate !== target) deckB.el.playbackRate = target
    this.host.hold(false)
    live.settleFrom = t
    live.paused = false
    if (!this.cancelTick) this.loop()
  }

  /** Сдвиг тона B уходит в 0 плавно за 8 тактов (§6.3). */
  private settle(now: number) {
    const p = this.pair!
    const live = this.live!
    const sec = (SHIFT_SETTLE_BARS * 240) / p.plan.tempoB
    const x = p.plan.shift ? (now - live.settleFrom!) / sec : 1
    void live.deckB!.chain.setShift(x >= 1 ? 1 : ratioOf(p.plan.shift * (1 - x)))
    if (x >= 1) {
      // A не отпущен — `TRANSITION_COMPLETED` напишет `releaseA` (последним, после `PROMOTE_COMPLETED`)
      const extra = `kind=${p.plan.kind}`
      if (live.aReleased) this.emit(live, 'TRANSITION_COMPLETED', extra, { active: ['B', 'B'] })
      else live.settledExtra = extra
      this.reset()
    }
  }

  /** `tempo=128→120 kind=bass sync=1 bars=16` — как план выглядит в журнале. */
  private planInfo(p: Pair<T, D>): string {
    const { plan } = p
    return `analysisA_ms=${p.anA.durationMs} analysisB_ms=${p.anB.durationMs} kind=${plan.kind} sync=${plan.sync ? 1 : 0} bars=${plan.bars} tempo=${Math.round(plan.tempoA)}→${Math.round(plan.tempoB)}`
  }

  /** Строка в журнал перехода (docs/BLEND_DIAG.md): снимок обоих деков и общую часть дописывает хост. */
  private emit(live: Live<T, D>, name: string, extra = '', opts: { op?: number; active?: ['A' | 'B', 'A' | 'B'] } = {}) {
    if (!this.host.event) return
    const tr = live.tr
    const now = live.promoted ? 'B' : 'A'
    const [activeFrom, activeTo] = opts.active ?? [now, now]
    this.host.event(name, extra, {
      id: tr.id,
      sinceMs: performance.now() - tr.t0,
      opMs: opts.op ?? 0,
      activeFrom,
      activeTo,
      a: tr.a,
      b: tr.b,
      deckA: tr.deckA,
      deckB: live.deckB,
    })
  }

  private later(sec: number, run: () => void) {
    const job = { run, timer: setTimeout(() => this.runJob(job), sec * 1000) }
    this.pending.add(job)
  }

  private runJob(job: { run: () => void; timer: ReturnType<typeof setTimeout> }) {
    if (!this.pending.delete(job)) return
    clearTimeout(job.timer)
    job.run()
  }

  private flush() {
    for (const job of [...this.pending]) this.runJob(job)
  }

  private freeze(t: number) {
    const p = this.pair!
    const live = this.live!
    if (!live.aReleased) freezeDeck(p.deckA.chain, p.curves, 'a', live.bar, t, p.gainMul)
    if (live.deckB) freezeDeck(live.deckB.chain, p.curves, 'b', live.bar, t, p.gainMul)
  }

  /** Тихо забыть план, пока переход не начался (сведение выключили, сменились настройки или пара). */
  private drop(): false {
    const live = this.live
    if (live && live.settleFrom === null && !live.promoted) this.emit(live, 'TRANSITION_FAILED', `reason=сброс_плана bar=${live.bar.toFixed(2)}`)
    if (this.live?.deckB) this.host.release(this.live.deckB)
    this.reset()
    return false
  }

  private reset() {
    const held = !!this.live && this.live.settleFrom === null
    this.token++
    this.previewPreference = null
    if (this.live) this.clearStart(this.live)
    this.stopTimer()
    this.setPair(null)
    this.live = null
    if (this.preparing) clearTimeout(this.preparing.timer)
    this.preparing = null
    this.current = null
    this.phase = 'idle'
    this.phaseErrMs = 0
    if (held) this.host.hold(false)
  }
}

/** Сведения о переходе для суточной сводки (lib/telemetry.ts); без плана — кроссфейд (`kind: 'none'`). */
function statOf(plan: TransitionPlan | null, anA: BlendAnalysis, anB: BlendAnalysis): TransitionStat {
  return {
    kind: plan?.kind ?? 'none',
    lenSec: plan && plan.tempoA > 0 ? (plan.bars * 240) / plan.tempoA : 0,
    beatmatch: plan?.sync ?? false,
    bpmA: anA.bpm,
    bpmB: anB.bpm,
    keyA: anA.key,
    keyB: anB.key,
    shift: plan?.shift ?? 0,
  }
}

function setRate(el: MediaLike, rate: number) {
  if (Math.abs(el.playbackRate - rate) > RATE_EPS) el.playbackRate = rate
}

/** Независимо рассчитанные планы должны сохранить именно выбранную музыкальную точку. */
function sameMoment(a: TransitionPlan, b: TransitionPlan): boolean {
  return a.kind === b.kind && a.outMs === b.outMs && a.inMs === b.inMs &&
    a.inAtBar === b.inAtBar && a.bars === b.bars && a.sync === b.sync && a.endAMs === b.endAMs &&
    a.tempoA === b.tempoA && a.tempoB === b.tempoB && a.beatRatio === b.beatRatio && a.shift === b.shift
}

/** Старт B ещё хотя бы за `MIN_LEAD_SEC` от позиции A. */
function ahead(plan: TransitionPlan, anA: BlendAnalysis, anB: BlendAnalysis, posMs: number, rateA: number): boolean {
  const startMs = plan.outMs + startBar(plan, anB) * barMs(anA)
  return startMs - posMs >= MIN_LEAD_SEC * 1000 * rateA
}

/** Integrate the same tempo curve as the engine for display; I/O, stalls and phase correction are intentionally excluded. */
export function plannedWallMs(plan: TransitionPlan, fromBar: number, toBar: number, fixed: boolean): number {
  const width = Math.max(0, toBar - fromBar)
  if (width === 0) return 0
  if (fixed || !plan.sync) return (240_000 * width) / plan.tempoA
  const samples = Math.ceil(width * 32)
  const step = width / samples
  let ms = 0
  for (let i = 0; i < samples; i++) {
    ms += (240_000 * step) / (tempoAt(plan, fromBar + (i + 0.5) * step) ?? plan.tempoA)
  }
  return ms
}

/** Где должен быть B (мс файла) на такте перехода. */
export function expectedB(plan: TransitionPlan, anB: BlendAnalysis, bar: number): number {
  const ratio = plan.sync ? plan.beatRatio : plan.tempoB / plan.tempoA
  return plan.inMs + (bar - plan.inAtBar) * ratio * barMs(anB)
}

/** Такт, с которого играет B: у синка — за 2 такта до входа (но не раньше начала файла), у «Эха» — на входе. */
export function startBar(plan: TransitionPlan, anB: BlendAnalysis): number {
  if (!plan.sync) return plan.inAtBar
  const fromFileStart = plan.inAtBar - plan.inMs / (plan.beatRatio * barMs(anB))
  return Math.max(plan.inAtBar - LEAD_BARS, fromFileStart)
}
