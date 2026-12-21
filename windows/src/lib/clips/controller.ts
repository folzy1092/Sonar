// Режим «Клипы» (SONAR_1_2_0 §3 «Состояния воспроизведения», «Непрерывный режим клипов»): чистый автомат без Svelte,
// сети и DOM — всё внешнее через `ClipHost`. Обёртка с реактивностью и настоящими зависимостями — `session.svelte.ts`.
//
// Главное:
// - флаг режима живёт только в сессии и отделён от состояния видео конкретной записи; «Пропустить клип» — на одну запись;
// - на каждый новый ref, пока режим включён и экран открыт: свой локальный файл → сохранённый выбор → поиск;
//   повторный рендер, повтор того же трека и возврат из меню заново не ищут (результат поиска — в памяти сессии);
// - один активный поиск: ответы прошлой записи, выключенного режима и старого запроса отбрасываются по номеру запроса;
// - музыка Sonar играет, пока видео не готово, и при любой ошибке; Sonar ставится на паузу только при реальном старте видео и
//   возобновляется, только если паузу поставил клип и пользователь с тех пор ничего не менял;
// - пока видео — источник (фаза `playing`), его пауза — пауза видео, а не возврат к музыке; после ручной паузы
//   музыка сама не запускается. Позиция музыки на момент входа в клип возвращается при выходе.
import { validId } from '../share-link'
import { serverClips, toCandidate, type ServerClip } from './candidates'
import { rankClips, scoreClip, type ClipRecording } from './match'
import { clipChoices, rememberClip, type ClipMemory } from './memory'
import { lastingFailure, ytFailure, YT_ENDED, YT_PLAYING, type ClipFailure } from './yt-embed'

export interface ClipTrack extends ClipRecording { ref: string }
// Гостевой поиск в providers/youtube/parse.rs возвращает только MUSIC_VIDEO_TYPE_OMV.
// Метка относится к ролику, возможность его встроить по-прежнему проверяет сам плеер.
function catalogDetails({ id, title, channel, source }: Pick<ServerClip, 'id' | 'title' | 'channel' | 'source'>) {
  return { id, title, channel, official: source === 'youtube-music' }
}
export interface ClipOption { id: string; title: string; channel: string; official: boolean; durationSec?: number; score?: number }
export interface ClipVideo {
  id: string
  source: 'auto' | 'saved' | 'chosen' | 'manual'
  title?: string
  channel?: string
  official?: boolean
  /** С какой секунды открыть: возврат на экран продолжает с того же места. */
  startSec: number
  playOnReady?: boolean
}
export type ClipNone = 'offline' | 'unconfigured' | 'quota' | 'limit' | 'unavailable' | 'signed_out' | 'error' | 'not_found' | 'weak'
export type ClipView =
  | { kind: 'off' }
  | { kind: 'idle' }
  | { kind: 'local'; ref: string }
  | { kind: 'searching'; ref: string }
  | { kind: 'choose'; ref: string; options: ClipOption[]; close: boolean }
  | { kind: 'none'; ref: string; reason: ClipNone; options: ClipOption[] }
  | { kind: 'skipped'; ref: string }
  | { kind: 'confirm'; ref: string; video: ClipVideo }
  /** loading — плеер грузится, играет Sonar; held — ждём конца перехода; cued — ждём нажатия в кадре; playing — источник звука и времени видео
   *  (в том числе на ручной паузе); yielded — Sonar заиграл сам, видео уступило; blocked — окно не дало запустить
   *  видео без нажатия, играет Sonar, пока не нажмут «играть» в кадре. */
  | { kind: 'video'; ref: string; video: ClipVideo; instance: number; phase: 'loading' | 'held' | 'cued' | 'starting' | 'playing' | 'yielded' | 'blocked' }
  | { kind: 'failed'; ref: string; video: ClipVideo; failure: ClipFailure }

export interface ClipHost {
  offline(): boolean
  remotelyDisabled(): boolean
  /** Поиск по названию, исполнителям и длительности. Ошибка — код `clip_search_*` или текст. */
  search(q: { title: string; artists: string[]; durationMs?: number }): Promise<unknown>
  /** К записи на этом устройстве привязан локальный видеофайл (он играет под звук Sonar, без YouTube). */
  hasLocal(ref: string): Promise<boolean>
  readMemory(): unknown
  writeMemory(memory: ClipMemory): void
  playing(): boolean
  currentRef(): string | null
  frameCommand(cmd: 'playVideo' | 'pauseVideo'): void
  frameAvailable(): boolean
  pause(): void
  resume(): void
  /** Позиция музыки Sonar, мс: запоминается при входе в клип и возвращается при выходе. */
  position(): number
  seek(ms: number): void
  next(): void
  /** Идёт переход (кроссфейд или сведение): посреди него в клип не входим. */
  transitioning(): boolean
  /** «В темпе трека» или DJ-сведение: переход к YouTube — только после явного согласия. */
  blending(): boolean
  later(fn: () => void, ms: number): () => void
}

const RESULTS_MAX = 100
const HOLD_MS = 500

/** Ошибка поиска → причина для экрана. */
export function searchFailure(e: unknown): ClipNone {
  const s = e instanceof Error ? e.message : String(e)
  if (s.includes('clip_search_unconfigured')) return 'unconfigured'
  if (s.includes('clip_search_quota')) return 'quota'
  if (s.includes('clip_search_limit')) return 'limit'
  if (s.includes('clip_search_unavailable')) return 'unavailable'
  if (s === 'signed_out' || s.startsWith('banned:')) return 'signed_out'
  return 'error'
}

export class ClipController {
  enabled = false
  view: ClipView = { kind: 'off' }
  private track: ClipTrack | null = null
  private visible = false
  private seq = 0
  private manualOnlyInstance = -1
  private frameInstance = 0
  private results = new Map<string, ServerClip[]>()
  private skipped = new Set<string>()
  private positions = new Map<string, number>()
  private pausedFor: string | null = null
  private musicMs: number | null = null
  private userPaused = false
  private queuedStart: number | null = null
  private cancelStart: (() => void) | null = null
  private confirmed = false
  private ended: string | null = null
  private cancelHold: (() => void) | null = null
  private listeners = new Set<(view: ClipView) => void>()

  constructor(private host: ClipHost) {}

  subscribe(fn: (view: ClipView) => void) { this.listeners.add(fn); return () => { this.listeners.delete(fn) } }
  private set(view: ClipView) { this.view = view; for (const fn of this.listeners) fn(view) }
  private fresh(id: number, ref: string) {
    return id === this.seq && !this.host.remotelyDisabled() && this.enabled && this.visible && this.track?.ref === ref && this.host.currentRef() === ref
  }
  private memory() { return this.host.readMemory() }

  // ——— режим ———

  /** Кнопка «Клип»: первое нажатие включает режим, второе выключает, отменяет поиск и возвращает обычный плеер. */
  toggle() { if (this.enabled) this.disable(); else this.enable() }

  enable() {
    if (this.enabled || this.host.remotelyDisabled()) return
    this.enabled = true
    this.confirmed = false
    this.skipped.clear()
    this.resolve()
  }

  /** Do not re-enable a previous session on expiry or remote re-enabling. */
  enforceRemoteOff() {
    if (!this.host.remotelyDisabled() || !this.enabled) return
    if (this.view.kind === 'video') this.host.frameCommand('pauseVideo')
    this.disable()
  }

  disable() {
    if (!this.enabled) return
    this.seq++
    this.leave()
    this.enabled = false
    this.set({ kind: 'off' })
  }

  /** Текущий трек плеера. Тот же ref (рендер, повтор трека) — ничего не делает. */
  setTrack(track: ClipTrack | null) {
    if (track && track.ref === this.track?.ref) { this.track = track; return }
    this.seq++
    this.leave(true)
    this.track = track
    this.ended = null
    this.resolve()
  }

  /** Экран открыт и окно видно. Скрытый экран — ни YouTube, ни поисков; на возврате — проверить текущий ref. */
  setVisible(visible: boolean) {
    if (visible === this.visible) return
    this.visible = visible
    if (!visible) {
      this.seq++
      this.leave()
      this.set(this.enabled ? { kind: 'idle' } : { kind: 'off' })
    } else this.resolve()
  }

  /** Сеть пропала — отменить поиск и встройку; вернулась — попробовать заново, если ждали сеть. */
  networkChanged() {
    if (this.host.remotelyDisabled() || !this.enabled || !this.visible) return
    if (this.host.offline()) {
      const v = this.view
      if (v.kind === 'searching' || v.kind === 'video' || v.kind === 'confirm' || v.kind === 'choose' || v.kind === 'failed') {
        this.seq++
        this.leave()
        this.set({ kind: 'none', ref: v.ref, reason: 'offline', options: [] })
      }
    } else if (this.view.kind === 'none' && this.view.reason === 'offline') {
      this.set({ kind: 'idle' })
      this.resolve()
    }
  }

  // ——— поиск ———

  private resolve() {
    if (this.host.remotelyDisabled()) { this.enforceRemoteOff(); return }
    if (!this.enabled) { this.set({ kind: 'off' }); return }
    const track = this.track
    if (!this.visible || !track) { this.set({ kind: 'idle' }); return }
    const ref = track.ref, v = this.view
    if ('ref' in v && v.ref === ref) return
    if (this.skipped.has(ref)) { this.set({ kind: 'skipped', ref }); return }
    const id = ++this.seq
    this.set({ kind: 'searching', ref })
    this.host.hasLocal(ref).catch(() => false).then(local => {
      if (!this.fresh(id, ref)) return
      if (local) { this.set({ kind: 'local', ref }); return }
      this.afterLocal(id, track)
    })
  }

  private afterLocal(id: number, track: ClipTrack) {
    const ref = track.ref
    if (this.host.offline()) { this.set({ kind: 'none', ref, reason: 'offline', options: [] }); return }
    const saved = clipChoices(this.memory(), ref).selected
    if (saved) { this.start(ref, { id: saved, source: 'saved', startSec: 0 }); return }
    const cached = this.results.get(ref)
    if (cached) { this.decide(ref, cached); return }
    this.search(id, track)
  }

  private search(id: number, track: ClipTrack, then?: () => void) {
    const ref = track.ref
    if (!this.fresh(id, ref)) return
    this.set({ kind: 'searching', ref })
    const artists = [...new Set([...(track.artists ?? []), track.artist].map(a => a.trim()).filter(Boolean))]
    const durationMs = track.durationMs && track.durationMs > 0 ? Math.round(track.durationMs) : undefined
    this.host.search({ title: track.title, artists, durationMs }).then(raw => {
      if (!this.fresh(id, ref)) return
      const items = serverClips(raw)
      this.results.delete(ref)
      this.results.set(ref, items)
      if (this.results.size > RESULTS_MAX) this.results.delete(this.results.keys().next().value!)
      if (then) then(); else this.decide(ref, items)
    }, e => {
      if (!this.fresh(id, ref)) return
      this.set({ kind: 'none', ref, reason: this.host.offline() ? 'offline' : searchFailure(e), options: [] })
    })
  }

  private options(ref: string, items: ServerClip[], excluded: ReadonlySet<string>): ClipOption[] {
    const rec = this.track!
    return items.filter(i => !excluded.has(i.id)).map(i => ({ item: i, s: scoreClip(rec, toCandidate(i, rec)) }))
      .sort((a, b) => b.s.score - a.s.score)
      .map(({ item, s }) => ({ ...catalogDetails(item), durationSec: item.duration_s, score: Math.round(s.score) }))
  }

  private decide(ref: string, items: ServerClip[]) {
    const rec = this.track
    if (!rec || rec.ref !== ref) return
    const { excluded } = clipChoices(this.memory(), ref)
    const decision = rankClips(rec, items.map(i => toCandidate(i, rec)), excluded)
    const suggestions = decision.kind === 'manual' ? new Set(decision.suggestions.map(s => s.candidate.id)) : null
    const visible = items.filter(item => item.source !== 'youtube-music' || !suggestions || suggestions.has(item.id))
    const options = this.options(ref, visible, excluded)
    if (decision.kind === 'auto') {
      const c = decision.match.candidate
      this.start(ref, { ...catalogDetails(c), source: 'auto', startSec: 0 })
    } else if (decision.kind === 'choose') {
      const ids = new Set(decision.matches.map(m => m.candidate.id))
      this.set({ kind: 'choose', ref, close: true, options: options.filter(o => ids.has(o.id)) })
    } else this.set({ kind: 'none', ref, reason: options.length ? 'weak' : 'not_found', options })
  }

  // ——— видео ———

  private start(ref: string, video: ClipVideo) {
    if (this.host.remotelyDisabled() || !validId('yt', video.id)) return
    video = { ...video, startSec: this.positions.get(ref + '|' + video.id) ?? video.startSec }
    if (this.host.blending() && !this.confirmed) { this.set({ kind: 'confirm', ref, video }); return }
    this.set({ kind: 'video', ref, video, instance: ++this.frameInstance, phase: 'loading' })
  }

  /** «Смотреть клип вместо сведения» — согласие на этот включённый режим. */
  confirm() {
    const v = this.view
    if (this.host.remotelyDisabled() || v.kind !== 'confirm') return
    this.confirmed = true
    this.set({ kind: 'video', ref: v.ref, video: { ...v.video, playOnReady: true }, instance: ++this.frameInstance, phase: 'loading' })
  }

  private current(ref: string, id: string) {
    const v = this.view
    // Очередь плеера меняется синхронно, а setTrack от Svelte может прийти уже после сообщения кадра.
    if (this.host.remotelyDisabled() || !this.enabled || !this.visible || this.track?.ref !== ref || this.host.currentRef() !== ref) return null
    return v.kind === 'video' && v.ref === ref && v.video.id === id ? v : null
  }

  /** Готовность кадра сама не включает видео. Ручной выбор передает один запрос на запуск. */
  videoReady(ref: string, id: string) {
    const v = this.current(ref, id)
    if (!v || v.phase !== 'loading' && v.phase !== 'held') return
    if (this.host.transitioning()) {
      this.set({ ...v, phase: 'held' })
      this.cancelHold?.()
      this.cancelHold = this.host.later(() => { this.cancelHold = null; this.videoReady(ref, id) }, HOLD_MS)
      return
    }
    if (v.instance === this.manualOnlyInstance) { this.set({ ...v, phase: 'blocked' }); return }
    this.set({ ...v, phase: 'cued' })
    if (v.video.playOnReady) this.queuedStart = v.instance
    this.frameUncovered()
  }

  /** «Смотреть» может закрывать меню, под которым тот же кадр уже готов. Дождаться именно этого кадра. */
  frameUncovered() {
    const v = this.view
    if (this.host.remotelyDisabled() || v.kind !== 'video' || this.queuedStart !== v.instance || !this.host.frameAvailable()) return
    this.startFromButton()
  }

  /** Готовность кадра сама по себе его не включает. Только выбор, подтверждение или кнопка Sonar. */
  startFromButton(): boolean {
    const v = this.view
    if (v.kind !== 'video' || !this.current(v.ref, v.video.id) ||
        !['cued', 'blocked', 'yielded'].includes(v.phase) || !this.host.frameAvailable() || this.host.transitioning()) return false
    this.queuedStart = null
    // Запрос play ещё не подтверждает звук: до PLAYING музыка и ее часы остаются текущими.
    this.set({ ...v, phase: 'starting' })
    this.cancelStart = this.host.later(() => { if (this.current(v.ref, v.video.id)?.instance === v.instance) this.videoStartTimeout(v.ref, v.video.id) }, 4000)
    this.host.frameCommand('playVideo')
    return true
  }

  private clearStart() { this.cancelStart?.(); this.cancelStart = null }

  cancelStarting(stayPaused = false) {
    const v = this.view
    if (this.host.remotelyDisabled() || v.kind !== 'video' || v.phase !== 'starting') return false
    this.clearStart()
    this.host.frameCommand('pauseVideo')
    if (stayPaused && this.host.playing()) this.host.pause()
    // События YouTube не содержат номера команды. После отмены старый iframe
    // не должен принять запоздалый PLAYING за новый клик пользователя.
    this.set({ ...v, video: { ...v.video, playOnReady: false }, instance: ++this.frameInstance, phase: 'loading' })
    return true
  }

  private takeOver(ref: string) {
    if (this.host.playing() && this.host.currentRef() === ref) {
      this.pausedFor = ref
      this.musicMs = this.host.position()
      this.host.pause()
    }
    this.userPaused = false
  }

  /** Видео — источник звука и времени: нижние кнопки, время и перемотка Sonar управляют им. */
  get driving() { return this.view.kind === 'video' && this.view.phase === 'playing' }

  /** Состояние плеера YouTube. Конец видео продвигает очередь один раз; реклама и ошибки — не конец песни. */
  videoState(ref: string, id: string, state: number) {
    const v = this.current(ref, id)
    if (!v) return
    if (state === YT_ENDED && v.phase === 'playing') {
      const key = ref + '|' + id
      if (this.ended === key) return
      this.ended = key
      this.positions.delete(key)
      this.seq++
      this.pausedFor = null
      this.musicMs = null
      this.userPaused = false
      this.set({ kind: 'skipped', ref })
      if (this.host.currentRef() === ref) this.host.next()
    } else if (state === YT_PLAYING && (v.phase === 'starting' || v.phase === 'cued' || v.phase === 'yielded' || v.phase === 'blocked')) {
      // Пользователь нажал ▶ в видимой встройке (autoplay=0). Загрузка или буферизация сюда не попадают.
      if (this.host.transitioning()) {
        this.clearStart()
        if (v.phase === 'starting') this.restore()
        this.set({ ...v, phase: 'held' })
        this.videoReady(ref, id)
        return
      }
      this.clearStart()
      this.takeOver(ref)
      this.set({ ...v, phase: 'playing' })
    }
  }

  /** Пользователь поставил видео на паузу или снова запустил — кнопкой Sonar или в самом плеере YouTube. */
  videoPaused(ref: string, id: string, paused: boolean) {
    const v = this.current(ref, id)
    if (v && v.phase === 'playing') this.userPaused = paused
  }

  /** Видео не пошло после команды «играть» (окно не дало запустить без нажатия): музыка — как была. */
  videoBlocked(ref: string, id: string) {
    const v = this.current(ref, id)
    if (!v || (v.phase !== 'playing' && v.phase !== 'starting') || this.userPaused) return
    this.clearStart()
    this.host.frameCommand('pauseVideo')
    this.restore()
    this.set({ ...v, phase: 'blocked' })
  }

  /** Нет подтверждения до таймера: кадр еще может прислать запоздалый PLAYING.
   * В отличие от явного onAutoplayBlocked, новое ручное нажатие принимаем уже от нового кадра. */
  videoStartTimeout(ref: string, id: string) {
    const v = this.current(ref, id)
    if (!v || this.userPaused || (v.phase !== 'starting' && v.phase !== 'playing')) return
    this.videoBlocked(ref, id)
    this.manualOnlyInstance = ++this.frameInstance
    this.set({ ...v, video: { ...v.video, playOnReady: false }, instance: this.manualOnlyInstance, phase: 'loading' })
  }

  videoTime(ref: string, id: string, sec: number) {
    if (this.current(ref, id) && Number.isFinite(sec) && sec >= 0) this.positions.set(ref + '|' + id, sec)
  }

  /** Ошибка IFrame API (2, 5, 100, 101, 150, 152, 153) или плеер не ответил: Sonar — как было, честная причина. */
  videoError(ref: string, id: string, code: number | 'timeout') {
    const v = this.current(ref, id)
    if (!v) return
    this.clearStart()
    const failure = code === 'timeout' ? 'timeout' : ytFailure(code)
    if (lastingFailure(failure)) this.host.writeMemory(rememberClip(this.memory(), ref, id, 'unavailable'))
    this.restore()
    this.set({ kind: 'failed', ref, video: v.video, failure })
  }

  /** Sonar заиграл сам (пользователь, медиаклавиша), пока шло видео: видео уступает, двух дорожек нет. */
  sonarStarted() {
    const v = this.view
    if (this.host.remotelyDisabled() || v.kind !== 'video') return
    if (v.phase === 'starting') {
      // Пользователь/пульт вновь запустил музыку, пока приходил ответ кадра: старой попытке больше не даем забирать звук.
      this.skip()
      return
    }
    if (v.phase !== 'playing') return
    this.pausedFor = null
    this.musicMs = null
    this.userPaused = false
    this.set({ ...v, phase: 'yielded' })
  }

  // ——— действия пользователя ———

  /** «Вернуться к треку» / «Пропустить клип»: только эта запись; режим остаётся, следующий трек — снова поиск. */
  skip() {
    if (this.host.remotelyDisabled()) return
    const v = this.view
    if (!('ref' in v) || v.kind === 'skipped') return
    this.seq++
    this.leave()
    this.skipped.add(v.ref)
    this.set({ kind: 'skipped', ref: v.ref })
  }

  /** «Это не тот клип»: запомнить отказ для записи и взять следующий подходящий, если он есть. */
  reject() {
    if (this.host.remotelyDisabled()) return
    const v = this.view
    if (v.kind !== 'video' && v.kind !== 'failed' && v.kind !== 'confirm') return
    const ref = v.ref
    this.host.writeMemory(rememberClip(this.memory(), ref, v.video.id, 'reject'))
    this.positions.delete(ref + '|' + v.video.id)
    this.seq++
    this.leave()
    this.set({ kind: 'idle' })
    const track = this.track
    if (!track || track.ref !== ref) return
    const id = ++this.seq
    const items = this.results.get(ref)
    if (items) this.decide(ref, items)
    else if (this.host.offline()) this.set({ kind: 'none', ref, reason: 'offline', options: [] })
    else this.search(id, track)
  }

  /** «Выбрать другой»: список кандидатов записи (с каналом и длительностью), без нового поиска, если он уже был. */
  chooseOther() {
    if (this.host.remotelyDisabled()) return
    const v = this.view
    const track = this.track
    if (!('ref' in v) || !track || v.ref !== track.ref) return
    const ref = v.ref
    this.seq++
    this.leave()
    const show = () => {
      const { excluded } = clipChoices(this.memory(), ref)
      this.set({ kind: 'choose', ref, close: false, options: this.options(ref, this.results.get(ref) ?? [], excluded) })
    }
    if (this.results.has(ref)) { show(); return }
    if (this.host.offline()) { this.set({ kind: 'none', ref, reason: 'offline', options: [] }); return }
    this.search(++this.seq, track, show)
  }

  /** Ручной поиск не меняет кэш автоподбора для этой записи. */
  searchFor(ref: string, raw: string): boolean {
    const title = raw.trim()
    if (this.host.remotelyDisabled() || !title || title.length > 200 || this.host.offline() || !this.visible || !this.enabled ||
        this.host.currentRef() !== ref || this.track?.ref !== ref ||
        (this.view.kind !== 'choose' && this.view.kind !== 'none')) return false
    const id = ++this.seq
    this.set({ kind: 'searching', ref })
    this.host.search({ title, artists: [] }).then(result => {
      if (!this.fresh(id, ref) || this.host.currentRef() !== ref || this.host.offline()) return
      const { excluded } = clipChoices(this.memory(), ref)
      const list = serverClips(result).filter(c => (c.source === 'youtube-music' || (c.embeddable && c.syndicated)) && !excluded.has(c.id))
      const options = list.map(c => ({ ...catalogDetails(c), durationSec: c.duration_s }))
      this.set({ kind: 'choose', ref, close: false, options })
    }, e => {
      if (this.fresh(id, ref) && this.host.currentRef() === ref)
        this.set({ kind: 'none', ref, reason: this.host.offline() ? 'offline' : searchFailure(e), options: [] })
    })
    return true
  }

  /** Выбор из списка — запомнить для записи и показать. */
  pick(id: string) {
    const v = this.view
    if (v.kind !== 'choose' && v.kind !== 'none') return
    if (this.host.remotelyDisabled() || !this.visible || !this.enabled || this.host.offline() || this.host.currentRef() !== v.ref || this.track?.ref !== v.ref) return
    const option = v.options.find(o => o.id === id)
    if (!option) return
    this.host.writeMemory(rememberClip(this.memory(), v.ref, id, 'choose'))
    this.seq++
    this.start(v.ref, { id, source: 'chosen', playOnReady: true, title: option.title, channel: option.channel, official: option.official, startSec: 0 })
  }

  /** Ручная ссылка YouTube (`ManualClipLink`): тот же плеер, выбор запоминается для записи. */
  playManual(ref: string, id: string): boolean {
    if (this.host.remotelyDisabled() || !validId('yt', id) || !this.visible || this.host.offline() || this.track?.ref !== ref || this.host.currentRef() !== ref) return false
    const memory = this.memory()
    if (clipChoices(memory, ref).selected !== id) this.host.writeMemory(rememberClip(memory, ref, id, 'choose'))
    // Уже показанный плеер второй onReady не пришлёт. Сохраняем его фазу, часы и владельца звука.
    // После ошибки current() пуст: повторная попытка получит новый iframe, даже для того же адреса.
    const current = this.current(ref, id)
    if (current) {
      if (current.phase !== 'playing' && current.phase !== 'starting') {
        this.queuedStart = current.instance
        this.frameUncovered()
      }
      return true
    }
    this.skipped.delete(ref)
    this.seq++
    this.leave()
    this.enabled = true
    this.positions.delete(ref + '|' + id)
    this.start(ref, { id, source: 'manual', startSec: 0, playOnReady: true })
    return true
  }

  /** Повторить поиск после сбоя сети или сервера. */
  retry() {
    if (this.host.remotelyDisabled()) return
    const v = this.view
    const track = this.track
    if (v.kind !== 'none' || !track || v.ref !== track.ref) return
    this.results.delete(v.ref)
    this.set({ kind: 'idle' })
    this.resolve()
  }

  // ——— выход из видео ———

  /** Остановить встройку. `trackChanged` — ушли на другой трек: Sonar уже играет сам, паузу клипа забываем. */
  private leave(trackChanged = false) {
    this.queuedStart = null
    this.clearStart()
    this.cancelHold?.()
    this.cancelHold = null
    if (trackChanged) { this.pausedFor = null; this.musicMs = null; this.userPaused = false; return }
    this.restore()
  }

  /** Вернуть звук Sonar, только если паузу поставил переход к клипу и с тех пор ничего не меняли. */
  private restore() {
    const ref = this.pausedFor, at = this.musicMs, held = this.userPaused
    this.pausedFor = null
    this.musicMs = null
    this.userPaused = false
    if (!ref || this.host.currentRef() !== ref || this.host.playing()) return
    // музыку за время клипа могли сдвинуть (клавиши перемотки) — возвращаем место, где её прервал клип
    if (at !== null && Math.abs(this.host.position() - at) > 1000) this.host.seek(at)
    // ручная пауза видео — музыка сама не запускается
    if (!held) this.host.resume()
  }
}
