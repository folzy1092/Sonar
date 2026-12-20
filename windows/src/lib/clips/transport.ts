// Один источник звука и времени в режиме клипа (docs/WINDOWS_CLIP_LYRICS_UI.md, P0): пока играет YouTube, нижние
// «играть/пауза», время, длительность, перемотка и громкость Sonar управляют видео через команды IFrame API
// (playVideo, pauseVideo, seekTo, setVolume), а события встроенного плеера (состояние, время, длительность)
// возвращаются в панель Sonar. Чистый класс без DOM: команды уходят через `send`, часы — общие с текстом песни.
//
// - события чужого плеера (прошлый ref или ролик) отбрасываются по ключу `ref|id`;
// - пауза — желание пользователя (`want`), а не смена источника: видео остаётся источником и стоит;
// - пауза или запуск кнопкой внутри YouTube отражаются в `want`, наша собственная пауза (меню закрыло кадр,
//   видео уступило Sonar) — нет;
// - playVideo без запуска за START_TIMEOUT_MS — окно не дало запустить видео без жеста (`blocked`).
import { Clock, HARD_SYNC } from '../../lyrics/core/clock'
import { YT_BUFFERING, YT_ENDED, YT_PAUSED, YT_PLAYING, type YtCommand } from './yt-embed'

export const START_TIMEOUT_MS = 4000
const SEEK_SETTLE_MS = 1500

export interface TransportHost {
  send(func: YtCommand, args?: unknown[]): void
  now(): number
  later(fn: () => void, ms: number): () => void
  /** Пользователь сам поставил видео на паузу (true) или снова запустил (false). */
  paused(key: string, paused: boolean): void
  /** playVideo ушёл, а видео так и не пошло. */
  blocked(key: string): void
}

export class VideoTransport {
  key: string | null = null
  ready = false
  /** Видео играет — по событиям самого плеера. */
  playing = false
  /** Пользователь хочет, чтобы видео играло. Ручная пауза — false, до его же «играть». */
  want = true
  /** Видео — источник (фаза `playing` контроллера). */
  active = false
  /** Кадр закрыт меню: видео стоит, но желание пользователя не меняется. */
  covered = false
  buffering = false
  bufferedFraction: number | null = null
  durationSec = 0
  private clock = new Clock()
  private pendingSeek: { until: number; tolerance: number } | null = null
  private sent: 'playVideo' | 'pauseVideo' | null = null
  private cancelStart: (() => void) | null = null
  private listeners = new Set<() => void>()

  constructor(private host: TransportHost) {}

  subscribe(fn: () => void) { this.listeners.add(fn); return () => { this.listeners.delete(fn) } }
  private changed() { for (const fn of this.listeners) fn() }
  private mine(key: string) { return key === this.key }

  /** Новый плеер (или никакого): всё прошлое забыто, часы — с секунды, с которой открыли ролик. */
  bind(key: string | null, startSec = 0) {
    this.stopWaiting()
    this.key = key
    this.ready = false
    this.playing = false
    this.want = true
    this.buffering = false
    this.bufferedFraction = null
    this.durationSec = 0
    this.sent = null
    this.clock = new Clock()
    this.pendingSeek = null
    this.clock.seek(Math.max(0, startSec))
    this.changed()
  }

  /** Секунда ролика на момент `ts` — плавно между редкими сводками плеера, без отката назад. */
  positionSec(ts = this.host.now()): number { return this.clock.read(ts) }
  get desired() { return this.active && !this.covered && this.want }

  setActive(active: boolean) { if (active !== this.active) { this.active = active; this.sync(); this.changed() } }
  setCovered(covered: boolean) { if (covered !== this.covered) { this.covered = covered; this.sync(); this.changed() } }

  // ——— события плеера YouTube ———

  onReady(key: string) {
    if (!this.mine(key) || this.ready) return
    this.ready = true
    this.sync()
    this.changed()
  }

  onState(key: string, state: number) {
    if (!this.mine(key)) return
    const ts = this.host.now()
    this.buffering = state === YT_BUFFERING
    if (state === YT_PLAYING) {
      this.stopWaiting()
      this.playing = true
      this.clock.play(this.clock.now(ts), ts)
      if (!this.covered && !this.want) {
        // запуск кнопкой внутри YouTube: следующая пауза там — снова ручная (иначе её не отличить от нашей)
        this.want = true
        this.sent = 'playVideo'
        this.host.paused(key, false)
      }
      // запустили внутри YouTube, а кадр закрыт меню — снова стоп
      if (!this.desired && this.active) this.post('pauseVideo')
    } else if (state === YT_BUFFERING) {
      this.playing = false
      this.clock.hold(this.clock.now(ts))
    } else if (state === YT_PAUSED || state === YT_ENDED) {
      this.playing = false
      this.clock.hold(this.clock.now(ts))
      if (state === YT_PAUSED && this.active && this.want && !this.covered && this.sent === 'playVideo') {
        // пауза кнопкой внутри YouTube: видео остаётся источником, музыка не играет сама
        this.want = false
        this.sent = 'pauseVideo'
        this.host.paused(key, true)
      }
    }
    this.changed()
  }

  /** true, если сводка принята и её можно запомнить как последнюю позицию ролика. */
  onTime(key: string, sec: number): boolean {
    if (!this.mine(key) || !Number.isFinite(sec) || sec < 0) return false
    const ts = this.host.now()
    // У seekTo нет ответа: до первой близкой сводки не возвращаем старое время на ползунок и в текст.
    // Если YouTube не перемотал, после короткого окна его фактическая позиция снова главнее.
    if (this.pendingSeek) {
      const expected = Math.min(this.clock.now(ts), this.clock.duration)
      if (ts < this.pendingSeek.until && Math.abs(sec - expected) > this.pendingSeek.tolerance) return false
      this.pendingSeek = null
      this.clock.seek(sec)
      if (this.playing) this.clock.play(sec, ts)
    } else if (sec < this.clock.now(ts) - HARD_SYNC) {
      // перемотали внутри YouTube назад — часы откатываются вместе с видео
      this.clock.seek(sec)
      if (this.playing) this.clock.play(sec, ts)
    } else if (this.playing) this.clock.sample(sec, ts)
    else this.clock.hold(sec)
    this.changed()
    return true
  }

  onBuffered(key: string, fraction: number) {
    if (!this.mine(key) || !Number.isFinite(fraction) || fraction < 0 || fraction > 1 || fraction === this.bufferedFraction) return
    this.bufferedFraction = fraction
    this.changed()
  }

  onDuration(key: string, sec: number) {
    if (!this.mine(key) || !(sec > 0) || sec === this.durationSec) return
    this.durationSec = sec
    this.clock.duration = sec
    this.changed()
  }

  // ——— кнопки Sonar ———

  /** «Играть / пауза» Sonar, пока источник — видео. */
  toggle() {
    if (!this.key) return
    this.want = !this.want
    this.host.paused(this.key, !this.want)
    this.sync()
    this.changed()
  }

  /** Перемотка ползунком Sonar или клавишами. */
  seek(sec: number) {
    if (!this.key || !Number.isFinite(sec)) return
    const max = this.durationSec > 0 ? this.durationSec : Infinity
    const to = Math.max(0, Math.min(sec, max))
    const ts = this.host.now()
    const delta = Math.abs(to - this.positionSec(ts))
    if (delta > 0) this.pendingSeek = { until: ts + SEEK_SETTLE_MS, tolerance: Math.min(1, delta / 2) }
    this.clock.seek(to)
    if (this.playing) this.clock.play(to, ts)
    this.host.send('seekTo', [to, true])
    this.changed()
  }

  /** Громкость Sonar 0…1 — та же кривая, что у музыки (квадрат), в процентах YouTube. */
  setVolume(volume: number) {
    if (!this.key || !this.ready) return
    const v = Math.max(0, Math.min(1, volume))
    this.host.send('setVolume', [Math.round(v * v * 100)])
  }

  // ——— внутреннее ———

  private post(func: 'playVideo' | 'pauseVideo') {
    this.host.send(func)
    this.sent = func
  }

  /** Привести видео к желаемому: играет, только если оно источник, не закрыто меню и пользователь не на паузе. */
  private sync() {
    if (!this.ready || !this.key) return
    const func = this.desired ? 'playVideo' : 'pauseVideo'
    // autoplay=0: готовая, но не запущенная встройка не требует команды pauseVideo.
    if (!this.desired && !this.sent && !this.playing) return
    if (func === this.sent) return
    // При нажатии родной кнопки YouTube PLAYING приходит до передачи управления. Не перезапускаем ролик.
    if (func === 'playVideo' && this.playing && this.sent === null) { this.sent = func; return }
    this.stopWaiting()
    this.post(func)
    if (func === 'playVideo' && !this.playing) {
      const key = this.key
      this.cancelStart = this.host.later(() => {
        this.cancelStart = null
        if (this.key === key && this.desired && !this.playing) this.host.blocked(key)
      }, START_TIMEOUT_MS)
    }
  }

  private stopWaiting() {
    this.cancelStart?.()
    this.cancelStart = null
  }
}
