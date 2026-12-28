// Нормализация громкости (Настройки → Плеер → Аудио): треки SoundCloud и Яндекса сведены очень
// по-разному — тихий лоу-фай после громкого фонка приходится докручивать руками. Выравниватель
// слушает сигнал после эквалайзера, держит медленную оценку громкости (RMS в дБ, тишину не считает)
// и плавно подводит усиление к общей цели. Не компрессор: внутри трека динамика не трогается —
// оценка меняется медленно (≈ 6 с), только первые секунды нового трека — быстрее.

/** Цель — средняя громкость RMS, дБFS (≈ −14 LUFS у обычной музыки). */
export const TARGET_DB = -18
/** Тише не делаем больше, чем на 9 дБ, громче — больше, чем на 6 (тихие записи не раздуваем шумом). */
export const MIN_GAIN_DB = -9
export const MAX_GAIN_DB = 6
/** Тише этого — пауза или затухание, в оценку не идёт. */
export const SILENCE_DB = -55

/** Усиление в дБ для оценки громкости `levelDb`. */
export function gainFor(levelDb: number): number {
  return Math.max(MIN_GAIN_DB, Math.min(MAX_GAIN_DB, TARGET_DB - levelDb))
}

/** Постоянная времени оценки: в первые секунды трека громче — догоняем сразу (иначе новый громкий трек
 *  стартует с усилением прошлого тихого и через пару секунд «проседает»), тише — не спеша. */
export function tauFor(fast: boolean, louder: boolean): number {
  if (!fast) return SLOW_MS
  return louder ? RISE_MS : FAST_MS
}

/** Постоянная времени усиления, с. В начале трека убавляем быстро (0,1 с), прибавляем за 0,3 с. После перехода
 *  (сведение, кроссфейд) новый трек уже звучит — быстрый догон слышен как резкий спад громкости на 1–2 дБ, поэтому
 *  там усиление едет за `AFTER_HOLD_TAU_SEC` в обе стороны (оценка при этом догоняет так же быстро). */
export function gainTauSec(fast: boolean, down: boolean, afterHold: boolean): number {
  if (!fast) return 1.2
  if (afterHold) return AFTER_HOLD_TAU_SEC
  return down ? 0.1 : 0.3
}

export const AFTER_HOLD_TAU_SEC = 1

/** Сглаживание оценки: за `dtMs` к новому замеру с постоянной времени `tauMs`. */
export function smooth(prev: number, sample: number, dtMs: number, tauMs: number): number {
  const k = 1 - Math.exp(-dtMs / tauMs)
  return prev + (sample - prev) * k
}

/** RMS кадра в дБFS. */
export function rmsDb(frame: Float32Array): number {
  let sum = 0
  for (let i = 0; i < frame.length; i++) sum += frame[i] * frame[i]
  const rms = Math.sqrt(sum / Math.max(1, frame.length))
  return rms > 0 ? 20 * Math.log10(rms) : -Infinity
}

const STEP_MS = 200
const FAST_MS = 1_500
const RISE_MS = 300
const SLOW_MS = 6_000
const FAST_FOR_MS = 4_000

export class Leveler {
  /** Узел усиления в цепочке: эквалайзер → он → анализатор волны → выход. */
  readonly node: GainNode
  private pre: GainNode
  private meter: AnalyserNode
  private frame: Float32Array<ArrayBuffer>
  private level: number | null = null
  private since = 0
  private timer: ReturnType<typeof setInterval> | null = null
  private on = false
  get enabled() { return this.on }
  private held = false
  /** Быстрое окно открыто концом перехода, а не новым треком: усиление — без резкого догона. */
  private afterHold = false

  constructor(private ctx: AudioContext) {
    this.node = ctx.createGain()
    this.pre = ctx.createGain()
    this.meter = ctx.createAnalyser()
    this.meter.fftSize = 2048
    this.frame = new Float32Array(this.meter.fftSize)
    // замер — до усиления (иначе выравниватель гонялся бы за собственным хвостом): вход раздваивается
    this.pre.connect(this.node)
    this.pre.connect(this.meter)
  }

  /** Вход: сюда приходит сигнал после эквалайзера; выход — `node`. */
  get input(): AudioNode {
    return this.pre
  }

  /** На паузе сохраняем поправку громкости, но не читаем анализатор. */
  setEnabled(on: boolean, playing = true) {
    this.on = on
    if (on && playing) {
      this.timer ??= setInterval(() => this.step(), STEP_MS)
    } else {
      if (this.timer !== null) clearInterval(this.timer)
      this.timer = null
      if (!on) this.node.gain.setTargetAtTime(1, this.ctx.currentTime, 0.4)
    }
  }

  /** Переход (кроссфейд, сведение): пока звучат два трека, оценка не копится и усиление стоит — затухающий
   *  хвост старого трека иначе тянет усиление вверх, и новый трек стартует громче нужного. После перехода
   *  оценка снова догоняет быстро. */
  hold(on: boolean) {
    if (this.held && !on) {
      this.since = performance.now()
      this.afterHold = true
    }
    this.held = on
  }

  /** Новый трек — первые секунды оценка догоняет быстрее. */
  trackChanged() {
    this.since = performance.now()
    this.afterHold = false
  }

  private step() {
    if (!this.on || this.held || this.ctx.state !== 'running') return
    this.meter.getFloatTimeDomainData(this.frame)
    const db = rmsDb(this.frame)
    if (!Number.isFinite(db) || db < SILENCE_DB) return
    const fast = performance.now() - this.since < FAST_FOR_MS
    const louder = this.level === null || db > this.level
    this.level = this.level === null ? db : smooth(this.level, db, STEP_MS, tauFor(fast, louder))
    const gain = 10 ** (gainFor(this.level) / 20)
    // убавить в начале трека — быстро, прибавить — как раньше; после перехода — плавно (`gainTauSec`)
    const down = gain < this.node.gain.value
    this.node.gain.setTargetAtTime(gain, this.ctx.currentTime, gainTauSec(fast, down, this.afterHold))
  }
}
