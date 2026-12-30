import { SONAR_REQUEST_FAILED, sonarFailureKey } from '../sonar-connection'
// Живая комната совместного прослушивания (docs/ROOMS.md, API.md «Комнаты»; порт ↔ iOS `ios/Sonar/Core/Rooms/RoomLive.swift` (правила менять в обоих местах), сервер `api/rooms.py`).
// REST — создать, позвать, найти мою открытую комнату (`room_api` в Rust: узкий белый список путей); игра — тот же
// сокет `WS /api/live`, что у личных сообщений: события `room.*` приходят как `live-event`, отправка — `live_send`.
// Сервер — источник истины. Своё действие показываем сразу как предсказание (`applyOp` ядра) и держим в очереди
// неподтверждённых (`pending`); настоящее состояние принимаем только по `room.state` с бо́льшим `rev` — не новее
// последнего снимка, он ничего не трогает. `rev` растёт на 1 за принятую операцию, поэтому новый снимок «съедает» столько
// наших операций, на сколько вырос `rev`, остальные накатываются поверх него заново. `room.error` или тишина дольше
// `PREDICT_TTL_MS` откатывают на последний снимок сервера. Оборвалась связь — по `live-state` шлём `room.join` заново
// (участник из комнаты не выходил, сервер отдаёт свежий снимок) и `room.leave`, если выход ещё не подтверждён.
// Часы сервера — по `pong` на пинги (`room-sync.ts`).
//
// Для порта на iPhone (правила те же):
// - выход: `room.leave` не теряем — помним комнату (`leaving`) и повторяем после переподключения, пока сервер не пришлёт
//   снимок без меня / `closed` или `not_member`; закрытая и «выходящая» комнаты заново не открываются из REST;
// - `room.error not_member` у принятой комнаты — нас там уже нет (убрали, приглашение отозвано): комнату забываем;
// - вход по приглашению ждёт ответа `JOIN_TTL_MS`, потом сдаётся с текстом;
// - пропал вход в аккаунт или включён офлайн — комнату забываем, плеер отпускаем;
// - автопереход на следующий трек делает только лидер: когда по часам сервера трек доиграл, шлёт `next` (один раз на
//   `rev` и трек); сервер сам треки не листает;
// - трек доиграл, а следующего нет — плеер стоит на конце, трек не перезагружается; повтор в комнате не работает.
import { untrack } from 'svelte'
import { LiveBindings } from '../live-bindings'
import { invoke } from '@tauri-apps/api/core'
import { isTauri } from '../tauri'
import { account } from '../account.svelte'
import { offline } from '../offline.svelte'
import { toast } from '../toast.svelte'
import { t } from '../i18n.svelte'
import { api, type RoomTrackDisplay, type Track } from '../api'
import { checkedRoomDisplay, localRoomTitle, ROOM_DISPLAY_CHUNK, roomYtRef } from './room-display'
import { dmLive } from '../dm/dm-live.svelte'
import type { DMMessage } from '../dm/dm-core'
import { sendSeed, type RoomSeed } from './room-seed'
import { batchInput, sendBatch, type BatchInput, type BatchAttempt, type BatchReply, type BatchProposal } from './room-batch'
import { privateSession } from '../private-session.svelte'
import { confirm } from '../confirm.svelte'
export { shareableTrack } from './room-seed'
import { router } from '../../app/router.svelte'
import type { PlayerCommand, RoomOnlyCommand } from '../../player/player.svelte'
import { roomContext } from './room-context'
import { roomSelection } from './room-selection.svelte'
import { anchorPosition, applyOp, canEditQueue, ROOM_QUEUE_MAX, roomSpeed, validSpeed, type Room, type RoomOp } from './room-core'
import { CLOCK_SAMPLES, clockOffset, serverTime, type ClockEstimate, type ClockSample } from './room-sync'
import { RoomPlayback } from './room-playback.svelte'

/** Предсказание держится не дольше: сервер молчит (`noop` без ответа) — возвращаем снимок сервера. */
export const PREDICT_TTL_MS = 3000
/** Запасной опрос REST, пока нет живого соединения и экран открыт. */
export const POLL_MS = 15_000
/** Вошли по приглашению, а сервер молчит (`room.state` / `room.error` нет) — не ждём вечно. */
export const JOIN_TTL_MS = 8000
const PING_GAP_MS = 250
const SUGGESTIONS_MAX = 20
const FILL_CHUNK = 20

export interface RoomLimit {
  free: number
  deep: number
}
export const DEFAULT_LIMIT: RoomLimit = { free: 4, deep: 8 }

export interface RoomInvite {
  room_id: string
  from: string
}

export interface RoomSuggestion {
  by: string
  ref: string
}

/** Сколько мест в комнате: решает подписка хоста. Свою знаем, чужую — только по тому, что уже сидит больше `free`. */
export function roomCapacity(limit: RoomLimit, memberCount: number, hostIsMeAndDeep: boolean): number {
  return hostIsMeAndDeep || memberCount > limit.free ? limit.deep : limit.free
}

/** Код ошибки сервера или ядра → текст без технических кодов. */
export function roomErrorText(code: string): string {
  switch (code) {
    case 'forbidden':
      return t('У этой роли нет на это прав')
    case 'late':
      return t('До конца трека слишком мало времени для сведения.')
    case 'bad_plan':
    case 'not_ready':
    case 'busy':
      return t('Сведение доступно, когда все участники подключены и поддерживают переход.')
    case 'bad_speed':
      return t('Выбери скорость от 0,5× до 2×')
    case 'incompatible':
      return t('Чтобы изменить скорость, всем в комнате нужно обновить Sonar')
    case 'full':
      return t('В комнате нет мест')
    case 'already_open':
      return t('У тебя уже есть открытая комната — закрой её или выйди')
    case 'not_allowed':
      return t('Этого человека нельзя позвать: он не в друзьях или закрыл приглашения')
    case 'closed':
      return t('Комната закрыта')
    case 'not_member':
      return t('Ты не в комнате')
    case 'bad_index':
      return t('Так нельзя: этот трек играет или очередь кончилась')
    case 'no_user':
      return t('Этого участника уже нет в комнате')
    case 'not_found':
      return t('Не нашлось: комнаты или человека нет')
    case 'self':
      return t('Себя звать не нужно')
    case 'too_many':
      return t('Столько людей сразу позвать нельзя')
    case 'bad_queue':
    case 'stale':
    case 'queue_changed':
      return t('Очередь изменилась. Проверь её перед отправкой.')
    case 'queue_incomplete':
      return t('Не удалось передать всю очередь. Попробуй ещё раз.')
    case 'queue_busy':
      return t('Есть незавершённые передачи. Попробуй через 15 минут.')
    case 'no_live':
      return t('Нет связи с сервером — комната подключится, когда она появится')
    case 'signed_out':
      return t('Нужно войти в аккаунт')
    default:
      return t('Не получилось: попробуй ещё раз')
  }
}

/** Ошибка команды Rust (`room:<code>`, `no_live`, `signed_out` или готовый текст про сеть) → текст для тоста. */
export function failText(e: unknown): string {
  const raw = e instanceof Error ? e.message : String(e)
  const code = raw.startsWith('room:') ? raw.slice(5) : raw
  if (/^[a-z_]+$/.test(code)) return roomErrorText(code)
  return raw.startsWith('banned:') ? t('Не получилось: попробуй ещё раз') : t(raw) // тексты Rust про сеть и офлайн — из общих словарей
}

const isRoom = (v: unknown): v is Room => {
  if (!v || typeof v !== 'object') return false
  const r = v as Room
  return typeof r.id === 'string' && typeof r.closed === 'boolean' && Number.isSafeInteger(r.rev) &&
    Array.isArray(r.members) && r.members.every(m => typeof m?.username === 'string' && m.username.length > 0 &&
      (m.queue_editor === undefined || typeof m.queue_editor === 'boolean') &&
      (m.next_ready == null || typeof m.next_ready === 'boolean') &&
      (m.vote_entry == null || typeof m.vote_entry === 'string')) &&
    (r.closed || r.members.some(m => m.username === r.host)) &&
    (r.blend === undefined || (!!r.blend && Array.isArray(r.blend.ready) &&
      r.blend.ready.every(name => typeof name === 'string') &&
      ['preparing','unavailable','armed'].includes(r.blend.stage))) &&
    Array.isArray(r.queue) && (r.speed === undefined || validSpeed(r.speed))
}

const isInvite = (v: unknown): v is RoomInvite =>
  !!v && typeof v === 'object' && typeof (v as RoomInvite).room_id === 'string' && typeof (v as RoomInvite).from === 'string'

const roomApi = <T>(method: 'GET' | 'POST', path: string, body?: unknown): Promise<T> =>
  isTauri ? invoke<T>('room_api', { method, path, body: body ?? null }) : Promise.reject(new Error('no_live'))

const liveSend = (msg: Record<string, unknown>): Promise<void> => invoke<void>('live_send', { msg })

export function roomLabel(room: Room): string {
  const host = room.members.find(m => m.username === room.host)
  return t('Комната') + ' · ' + (host?.display_name || room.host)
}

export interface RoomAccess { version: number; paused: boolean; password_required: boolean; can_remove?: boolean }
type RoomAccessUpdate = { version: number; paused?: boolean; password?: string | null }

function entryError(e: unknown): string {
  // Не выводим тело запроса, даже если его вернёт нестандартный сервер.
  switch (e) {
    case 'room:too_many': return t('Слишком много попыток. Попробуй через минуту.')
    case 'room:wrong_password': return t('Неверный пароль комнаты')
    case 'room:stale': return t('Состояние комнаты изменилось. Попробуй ещё раз.')
    case 'room:entry_paused': return t('Хост приостановил вход в комнату')
    case 'room:closed':
    case 'room:not_member':
    case 'room:full': return failText(e)
    default: return t('Не получилось: попробуй ещё раз')
  }
}

export type RoomBatchTarget = { id: string; valid: () => boolean }

class RoomLive {
  /** Что показываем: снимок сервера или наше предсказание поверх него. */
  room = $state<Room | null>(null)
  /** Действует только на этом устройстве и до выхода из этой комнаты. */
  localPaused = $state(false)
  invites = $state<RoomInvite[]>([])
  entryId = $state<string | null>(null)
  /** Кого зовём из ЛС или списка друзей. При входе друга отметка больше не нужна. */
  inviting = $state<string[]>([])
  invited = $state<string[]>([])
  private offlineEpoch = 0
  suggestions = $state<RoomSuggestion[]>([])
  batchProtocol = $state(false)
  batchBusy = $state(false)
  proposals = $state<BatchProposal[]>([])
  private priorBatch = $state.raw<{ input: BatchInput; privacy: number } | null>(null)
  private batchAttempt = $state.raw<{ attempt: BatchAttempt; target: RoomBatchTarget } | null>(null)
  private proposalRequest = 0
  private proposalLoading = false
  private batchConfirmId: number | undefined

  get personalBatch() { return this.priorBatch && privateSession.publicSince(this.priorBatch.privacy) ? this.priorBatch.input : null }
  get batchRetry() { return !!this.batchAttempt && this.batchAttempt.target.valid() }
  get inActiveRoom() { return this.roomId !== null || (!!this.room && !this.room.closed) }
  limit = $state<RoomLimit>(DEFAULT_LIMIT)
  /** Карточки треков очереди (ref → трек), дозаполняются по мере прихода состояния. */
  tracks = $state(new Map<string, Track>())
  /** Public guest metadata is display-only, never passed to RoomPlayback/track(). */
  displayTracks = $state(new Map<string, RoomTrackDisplay>())
  loaded = $state(false)
  /** Запрос списка упал — экран показывает причину, если она известна, а не вечное «Загружаю…». */
  loadFailed = $state(false)
  loadIssue = $state(SONAR_REQUEST_FAILED)
  busy = $state(false)
  clock = $state<ClockEstimate | null>(null)

  private closing: ReturnType<typeof setTimeout> | null = null
  private roomId: string | null = null
  private confirmed: Room | null = null
  private pendingPause: { baseRev: number; rejected: boolean; check?: string } | null = null
  /** Наши операции, которых сервер ещё не подтвердил (уже показаны поверх `confirmed`). */
  private pending: RoomOp[] = []
  /** Комната, из которой вышли, но сервер ещё не подтвердил выход: `room.leave` повторяем после переподключения. */
  private leaving: string | null = null
  private joinTimer: ReturnType<typeof setTimeout> | null = null
  private advanceTimer: ReturnType<typeof setTimeout> | null = null
  /** Для какого `комната:rev:трек` автопереход уже отправлен — второй раз на тот же снимок не шлём. */
  private advancedKey = ''
  private stopWatch: (() => void) | null = null
  /** «Не сейчас» убирает баннер и счётчик, но карточка в личном чате остаётся рабочей. */
  private deferred = $state<RoomInvite[]>([])
  private inviteVersion = 0
  private samples: ClockSample[] = []
  private owner = ''
  private ownerSession = -1
  private roomEpoch = 0
  private joinIntent: number | undefined
  private listRequest = 0
  private rollback: ReturnType<typeof setTimeout> | null = null
  private timer: ReturnType<typeof setInterval> | null = null
  private readonly liveBindings = new LiveBindings()
  private asking = new Set<string>()
  private displayWanted = new Set<string>()
  private displayAsked = new Set<string>()
  private displayBusy = false
  private displayFlight = 0
  private blendRequest: { room: string; rev: number } | null = null
  blendProtocol = $state(false)
  private get transportVersion() { return this.blendProtocol ? 3 : 2 }
  private playback = new RoomPlayback({
    resolve: (ref) => this.track(ref),
    serverNow: () => this.now(),
    blendReady: (room, ready) => {
      const p = room.blend
      if (!p || p.stage !== 'preparing' || (ready && p.ready.includes(this.me))) return
      this.sendBlend(room, { type: 'blend.ready', id: p.id, ready })
    },
  })

  sendBlend(room: Room, operation: Record<string, unknown>) {
    if (!this.blendProtocol || !this.usable || this.owner !== this.me || this.ownerSession !== account.sessionGeneration ||
        room.id !== this.roomId || room.rev !== this.confirmed?.rev || this.pending.length || room.closed) return
    const current = this.currentRoom()
    this.blendRequest = { room:room.id, rev:room.rev }
    void liveSend({ type: 'room.op', room: room.id, op: operation, client_rev: room.rev }).catch(() => {
      if (!current() || this.confirmed?.rev !== room.rev) return
      void this.sendJoin()
    })
  }

  get usable(): boolean {
    return isTauri && account.signedIn && !offline.on
  }

  get me(): string {
    return account.user?.username ?? ''
  }

  /** Часы сервера сейчас (по лучшему из пингов). */
  now(): number {
    return serverTime(Date.now(), this.clock)
  }

  private resetIfOtherAccount() {
    if (this.owner === this.me && this.ownerSession === account.sessionGeneration) return
    this.owner = this.me
    this.ownerSession = account.sessionGeneration
    this.busy = false
    this.asking = new Set()
    this.tracks = new Map()
    this.clock = null
    this.samples = []
    this.clear()
    this.leaving = null
    this.invites = []
    this.deferred = []
    this.inviteVersion++
    this.loaded = false
    this.loadFailed = false
    this.batchProtocol = false
    this.limitLoaded = false
  }

  private cancelClose() {
    if (this.closing !== null) clearTimeout(this.closing)
    this.closing = null
  }

  private finishRoom(ending?: Room) {
    ++this.listRequest
    this.clear(ending)
    const thread = dmLive.threads.find(th => th.id === dmLive.active)
    router.finishRoom(thread?.id ?? '', account.sessionGeneration)
  }

  /** Освободить плеер при выходе, закрытии или смене аккаунта. */
  private clear(ending?: Room) {
    if (ending) roomSelection.finish(this.confirmed, ending, this.tracks, this.closing !== null)
    else roomSelection.clear()
    this.entryId = null
    this.cancelClose()
    ++this.roomEpoch
    this.asking = new Set()
    this.displayWanted = new Set()
    this.displayAsked = new Set()
    this.displayBusy = false
    ++this.displayFlight
    this.displayTracks = new Map()
    this.roomId = null
    this.joinIntent = undefined
    this.localPaused = false
    this.advancedKey = ''
    this.inviting = []
    this.invited = []
    this.blendRequest = null
    this.confirmed = null
    this.pendingPause = null
    this.room = null
    this.suggestions = []
    this.cancelBatchConfirm()
    this.priorBatch = null
    this.batchAttempt = null
    this.batchBusy = false
    this.proposals = []
    ++this.proposalRequest
    this.proposalLoading = false
    this.pending = []
    this.cancelRollback()
    this.cancelJoinTimer()
    this.cancelAdvance()
    this.playback.stop()
  }

  private cancelJoinTimer() {
    if (this.joinTimer) clearTimeout(this.joinTimer)
    this.joinTimer = null
  }

  private cancelAdvance() {
    if (this.advanceTimer) clearTimeout(this.advanceTimer)
    this.advanceTimer = null
  }

  private cancelRollback() {
    if (this.rollback) clearTimeout(this.rollback)
    this.rollback = null
  }

  // ——— подписка на живые события ———

  /** Всегда, пока Sonar запущен и вошли (вызывает App): приглашение приходит и вне экрана «Сообщество». */
  async listenGlobal() {
    if (!isTauri) return
    const active = await this.liveBindings.start(event => this.onLive(event), () => this.onConnected())
    if (!active?.()) return
    // вышли из аккаунта или включили офлайн — комнаты у нас больше нет, плеер отпускаем
    this.stopWatch ??= $effect.root(() => {
      $effect(() => {
        if (!roomSelection.allowed) untrack(() => roomSelection.clear())
        if (privateSession.active) untrack(() => {
          this.cancelBatchConfirm(); this.priorBatch = null; this.batchAttempt = null; this.batchBusy = false; this.proposals = []
          ++this.proposalRequest; this.proposalLoading = false
        })
      })
      $effect(() => {
        const usable = this.usable, me = this.me, session = account.sessionGeneration
        untrack(() => {
          if (!usable) this.syncUsable()
          else if (this.owner !== me || this.ownerSession !== session) this.resetIfOtherAccount()
        })
      })
    })
    if (this.usable) void this.load()
  }

  stopGlobal() {
    this.liveBindings.stop()
    this.stop()
    this.stopWatch?.()
    this.stopWatch = null
  }

  /** Экран «Сообщество» открыт: запасной опрос, пока живого соединения нет или список так и не загрузился. */
  start() {
    void this.load()
    if (this.timer) return
    const timer = this.timer = setInterval(async () => {
      const live = await invoke<boolean>('live_connected').catch(() => false)
      if (this.timer === timer && (!live || !this.loaded)) void this.load()
    }, POLL_MS)
  }

  stop() {
    if (this.timer) clearInterval(this.timer)
    this.timer = null
  }

  /** Нет входа в аккаунт или включён офлайн — комнаты у нас нет, плеер отпускаем (эффект выше и первое же событие). */
  syncUsable() {
    if (this.usable) return
    this.offlineEpoch++
    this.busy = false
    this.invites = []
    this.deferred = []
    this.loaded = false
    this.clear()
  }

  private currentSession() {
    const owner = this.me, session = account.sessionGeneration, epoch = this.offlineEpoch
    return () => this.usable && this.me === owner && account.sessionGeneration === session && this.offlineEpoch === epoch
  }

  private currentRoom() {
    const current = this.currentSession(), epoch = this.roomEpoch
    return () => current() && epoch === this.roomEpoch
  }

  private onConnected() {
    if (!this.usable) return
    this.resetIfOtherAccount()
    void this.measureClock()
    void this.sendJoin()
    void this.sendLeave()
    // При переподключении ждём ответ room.join. Параллельный GET не снимает личную паузу.
    void this.load(false)
  }

  private async measureClock() {
    const current = this.currentSession()
    for (let i = 0; i < CLOCK_SAMPLES; i++) {
      if (i) await new Promise((r) => setTimeout(r, PING_GAP_MS))
      if (!current()) return
      await liveSend({ type: 'ping', t0: Date.now() }).catch(() => {})
    }
  }

  private async sendJoin() {
    if (!this.roomId) return
    const check = this.pendingPause ? crypto.randomUUID() : undefined
    if (this.pendingPause) this.pendingPause.check = check
    await liveSend({ type: 'room.join', transport_version: this.transportVersion, room: this.roomId, ...(check && { pause_check: check }) }).catch(() => {}) // связи нет — уйдёт по `live-state`
  }

  private onLive(ev: Record<string, unknown>) {
    if (!this.usable) return this.syncUsable()
    this.resetIfOtherAccount()
    switch (ev.type) {
      case 'pong':
        return this.onPong(ev)
      case 'room.state':
        this.onState(ev.room, ev.pause_check)
        return
      case 'room.error':
        return this.onError(ev.room, ev.code)
      case 'room.suggested':
        return this.onSuggested(ev)
      case 'room.invite':
        return this.onInvite(ev)
    }
  }

  private onPong(ev: Record<string, unknown>) {
    const sent = Number(ev.t0)
    const server = Number(ev.server_ts)
    if (!Number.isFinite(sent) || !Number.isFinite(server)) return
    this.samples = [...this.samples, { sent, server, received: Date.now() }].slice(-(CLOCK_SAMPLES * 2))
    this.clock = clockOffset(this.samples)
  }

  private onState(snapshot: unknown, check?: unknown) {
    if (!isRoom(snapshot)) return
    if (snapshot.id === this.leaving) return this.onLeaveState(snapshot)
    if (snapshot.id !== this.roomId) return
    const pause = this.pendingPause
    if (check !== undefined && check !== pause?.check) return
    this.cancelJoinTimer()
    const base = this.confirmed
    // После stale может прийти уже знакомая чужая ревизия. Повтор исходного снимка
    // принимаем только в ответ на нашу последнюю явную сверку.
    const checked = check !== undefined || (pause?.rejected && snapshot.rev > pause.baseRev)
    if (base && (snapshot.rev < base.rev || (snapshot.rev === base.rev && !checked))) return
    if (snapshot.closed || !snapshot.members.some(m => m.username === this.me)) {
      toast.show(roomErrorText(snapshot.closed ? 'closed' : 'not_member'))
      return this.finishRoom(snapshot)
    }
    this.blendRequest = null
    this.confirmed = snapshot
    const index = this.pending.findLastIndex(op => op.type === 'pause')
    if (checked) {
      if (check !== undefined && !pause?.rejected && snapshot.playing && !snapshot.closed) {
        toast.show(t('Не удалось поставить комнату на паузу. Попробуй ещё раз.'))
      }
      this.pending = []
    } else if (pause && index >= 0 && snapshot.playing && !snapshot.closed) {
      // Чужое действие увеличивает rev, но не подтверждает паузу хоста.
      this.pending = this.pending.slice(index)
    } else {
      this.pending = this.pending.slice(base ? snapshot.rev - base.rev : 0)
    }
    const next = this.predicted()
    if (next.playing || next.closed || !this.pending.some(op => op.type === 'pause')) this.pendingPause = null
    if (!this.pending.length) this.cancelRollback()
    this.adopt(next)
  }

  /** Снимок сервера с нашими неподтверждёнными операциями поверх; операция, которая больше не проходит, и всё после неё — отброшены. */
  private predicted(): Room {
    let room = this.confirmed as Room
    const kept: RoomOp[] = []
    for (const op of this.pending) {
      const res = applyOp(room, this.me, op, this.now(), Number.MAX_SAFE_INTEGER)
      if (!res.ok) break
      room = res.room
      kept.push(op)
    }
    this.pending = kept
    return room
  }

  /** Показать комнату (снимок сервера или предсказание), подтянуть карточки треков, плеер — под комнату. */
  private adopt(room: Room) {
    this.room = room
    if (this.suggestions.length && !canEditQueue(room, this.me)) this.suggestions = []
    this.trimDisplay()
    this.invited = this.invited.filter((name) => !room.members.some((m) => m.username === name))
    void this.fillTracks(room.queue.map((q) => q.ref))
    this.requestDisplay(room.queue.slice(room.pos, room.pos + 2).map(q => q.ref))
    this.follow(room)
    this.scheduleAdvance()
  }

  private onError(roomId: unknown, code: unknown) {
    if (typeof code !== 'string') return
    if (roomId === this.leaving) {
      if (code === 'not_member' || code === 'closed') {
        ++this.listRequest
        this.leaving = null
      }
      return
    }
    if (roomId !== this.roomId) return
    this.cancelClose()
    if (!this.confirmed && this.roomId && (code === 'password_required' || code === 'entry_paused')) {
      this.cancelJoinTimer()
      const id = this.roomId
      this.roomId = null
      if (code === 'password_required') this.entryId = id
      else {
        toast.show(entryError('room:entry_paused'))
        void this.load(false)
      }
      return
    }
    const blend = this.blendRequest
    this.blendRequest = null
    if (blend && blend.room === roomId && blend.rev === this.confirmed?.rev && code === 'incompatible') {
      toast.show(t('Сведение доступно, когда все участники подключены и поддерживают переход.'))
      return
    }
    if (code === 'early' && this.confirmed?.blend?.stage === 'armed') {
      this.advancedKey = ''
      const current = this.currentRoom()
      setTimeout(() => { if (current()) this.scheduleAdvance() }, 350)
      return
    }
    toast.show(code === 'stale' && !this.pending.some(op => op.type === 'queue.clear')
      ? t('Состояние комнаты изменилось. Попробуй ещё раз.') : roomErrorText(code))
    if (code === 'stale' && this.pendingPause) {
      this.pendingPause.rejected = true
      return
    }
    this.cancelRollback()
    this.cancelJoinTimer()
    this.pendingPause = null
    this.pending = []
    const known = this.confirmed
    if (code === 'closed' || code === 'not_member') return this.finishRoom()
    if (!known) {
      // не пустили (нет мест, закрыта, не звали): комнаты у нас нет
      this.roomId = null
      this.room = null
      return
    }
    this.adopt(known) // откат предсказания
  }

  /** Снимок комнаты, из которой выходим: без меня (или закрытая) — выход подтверждён, иначе опоздавший. */
  private onLeaveState(snapshot: Room) {
    if (snapshot.closed || !snapshot.members.some((m) => m.username === this.me)) {
      ++this.listRequest
      this.leaving = null
    }
  }

  private onSuggested(ev: Record<string, unknown>) {
    if (ev.room !== this.roomId || typeof ev.by !== 'string' || typeof ev.ref !== 'string') return
    if (!this.room || !canEditQueue(this.room, this.me)) return
    const known = this.suggestions.some((s) => s.by === ev.by && s.ref === ev.ref)
    if (known) return
    this.suggestions = [...this.suggestions, { by: ev.by, ref: ev.ref }].slice(-SUGGESTIONS_MAX)
    this.trimDisplay()
    void this.fillTracks([ev.ref])
    toast.show(t('{name} предлагает трек в комнату', { name: this.nameOf(ev.by) }), 2600, null, null, ev.by)
  }

  private contactRevision = 0

  refreshContact(peer: string) {
    this.contactRevision++
    this.inviteVersion++
    // Пригласить мог и третий участник общей комнаты. Проверяем все приглашения заново.
    for (const invite of [...this.invites, ...this.deferred]) toast.dismissPeer(invite.from)
    if (!this.confirmed && (this.roomId || this.entryId)) this.clear()
    this.invited = this.invited.filter(name => name !== peer)
    this.inviting = this.inviting.filter(name => name !== peer)
    this.suggestions = this.suggestions.filter(s => s.by !== peer)
    this.trimDisplay()
    this.invites = []
    this.deferred = []
    void this.load()
  }

  private onInvite(ev: Record<string, unknown>) {
    if (typeof ev.room_id !== 'string' || typeof ev.from !== 'string') return
    const id = ev.room_id
    const from = ev.from
    const revision = this.contactRevision
    const current = this.currentSession()
    this.forgetInvite(id)
    this.invites = [...this.invites, { room_id: id, from }]
    toast.show(t('{name} зовёт тебя в комнату', { name: from }), 8000, {
      label: t('Войти'),
      run: () => {
        if (!current() || revision !== this.contactRevision || !this.invites.some(i => i.room_id === id && i.from === from)) return
        if (this.roomId && this.roomId !== id) return void toast.show(roomErrorText('already_open'))
        router.go('social')
        void this.accept(id)
      },
    }, null, from)
  }

  // ——— REST ———

  /** Моя открытая комната и приглашения; лимиты мест — раз за запуск. */
  async load(verifyAbsence = true) {
    if (!this.usable) return
    this.resetIfOtherAccount()
    const current = this.currentRoom()
    const before = this.confirmed
    const intent = this.playback.intentVersion
    const request = ++this.listRequest
    const version = ++this.inviteVersion
    let issue = SONAR_REQUEST_FAILED
    const [mine] = await Promise.all([
      roomApi<{ rooms: Room[]; invites: RoomInvite[] }>('GET', 'rooms').catch((e) => { issue = sonarFailureKey(e); return null }),
      this.loadLimit(),
    ])
    if (!current() || request !== this.listRequest) return
    if (!mine) {
      this.loadIssue = issue
      this.loadFailed = true
      return
    }
    // В пути могло прийти более новое room.invite, либо человек уже нажал «Войти».
    if (version === this.inviteVersion) {
      const invites = Array.isArray(mine.invites) ? mine.invites.filter(isInvite) : []
      this.deferred = this.deferred.filter(d => invites.some(i => i.room_id === d.room_id && i.from === d.from))
      this.invites = invites.filter(i => !this.deferred.some(d => d.room_id === i.room_id))
    }
    if (!Array.isArray(mine.rooms) || !mine.rooms.every(isRoom)) {
      this.loadFailed = true
      this.loadIssue = SONAR_REQUEST_FAILED
      return
    }
    const rooms = mine.rooms
    // в моих открытых комнатах той, из которой выходим, уже нет — выход состоялся
    if (this.leaving && !rooms.some((r) => r.id === this.leaving)) this.leaving = null
    const open = rooms.find((r) => !r.closed && r.id !== this.leaving)
    if (!this.roomId && open && !this.room && !this.busy) {
      this.open(open, intent)
    } else if (this.roomId) {
      const fresh = rooms.find((r) => r.id === this.roomId)
      // живого соединения нет — снимок из REST (тот же `rev`-фильтр)
      if (fresh) this.onState(fresh)
      else if (verifyAbsence && before && this.confirmed === before) {
        // Полный список дан после входа, за время запроса нового снимка не было.
        toast.show(roomErrorText('not_member'))
        this.finishRoom()
      }
    }
    this.loaded = true
    this.loadFailed = false
  }

  private limitLoaded = false

  private async loadLimit() {
    if (this.limitLoaded) return
    const current = this.currentSession()
    const cfg = await roomApi<{ room_limit?: Partial<RoomLimit>; room_blend_version?: number; room_queue_batches_version?: number }>('GET', 'config').catch(() => null)
    if (!current() || !cfg) return
    this.limitLoaded = true
    this.blendProtocol = cfg.room_blend_version === 1
    this.batchProtocol = cfg.room_queue_batches_version === 1
    if (this.blendProtocol && this.roomId && this.usable) void this.sendJoin()
    const { free, deep } = cfg.room_limit ?? {}
    if (Number.isInteger(free) && Number.isInteger(deep)) this.limit = { free: free as number, deep: deep as number }
  }

  /** Принять комнату с сервера как свою и подписаться на неё по сокету. */
  private open(room: Room, intent: number, keepPersonal = true) {
    const prior = keepPersonal ? this.capturePersonalBatch() : null
    this.clear()
    this.priorBatch = prior
    this.joinIntent = intent
    roomSelection.enter(room.id)
    this.forgetInvite(room.id)
    this.roomId = room.id
    this.confirmed = room
    this.adopt(room)
    void this.sendJoin()
  }

  /** Новая комната (я — хост). `invite` — ники друзей: все проверяются до создания. → удалось ли. */
  async create(invite: string[] = [], seed?: RoomSeed): Promise<boolean> {
    if (!this.usable || this.busy || this.roomId) return false
    const session = this.currentSession(), current = this.currentRoom()
    const intent = this.playback.intentVersion
    this.busy = true
    try {
      const room = seed
        ? await sendSeed(seed, invite, (path, body) => roomApi('POST', path, body), current)
        : await roomApi<Room>('POST', 'rooms', { invite })
      if (!current() || !isRoom(room) || room.host !== this.me) return false
      if (room.closed) {
        seed?.expired?.()
        toast.show(roomErrorText('closed'))
        return false
      }
      if (seed && room.rev === 1 && (room.queue.length !== seed.tracks.length || room.pos !== seed.pos ||
          room.queue.some((entry, i) => entry.ref !== seed.tracks[i].ref))) throw new Error('room:queue_incomplete')
      if (seed) this.remember(seed.tracks)
      this.open(room, intent, seed?.mode !== 'all')
      this.invited = [...invite]
      return true
    } catch (e) {
      if (current()) toast.show(failText(e))
      return false
    } finally {
      if (session()) this.busy = false
    }
  }

  /** Позвать друга в текущую комнату. */
  async invite(username: string, name = username): Promise<boolean> {
    const id = this.roomId
    if (!id || !this.usable || this.inviting.includes(username)) return false
    const current = this.currentRoom()
    this.inviting = [...this.inviting, username]
    try {
      const r = await roomApi<{ sent: boolean }>('POST', `rooms/${encodeURIComponent(id)}/invite`, { username })
      if (!current() || this.roomId !== id || !this.inviting.includes(username)) return false
      if (r.sent && !this.invited.includes(username) && !this.room?.members.some((m) => m.username === username)) {
        this.invited = [...this.invited, username]
      }
      toast.show(r.sent ? t('{name} позван в комнату', { name }) : t('{name} уже в комнате', { name }))
      return r.sent
    } catch (e) {
      if (current() && this.roomId === id) toast.show(failText(e))
      return false
    } finally {
      if (current() && this.roomId === id) this.inviting = this.inviting.filter((u) => u !== username)
    }
  }

  /** Карточка уходит в исходный диалог только после серверного приглашения, отдельно от черновика. */
  async inviteFromChat(
    threadId: string, peer: string, name: string, seed: RoomSeed | undefined,
    send: (m: DMMessage) => void | boolean | Promise<boolean | void>,
  ): Promise<boolean> {
    if (!this.usable || this.busy || !peer || !threadId || peer === this.me || threadId.startsWith('g:')) return false
    const current = this.currentSession()
    const open = this.room && !this.room.closed ? this.room : null
    if (open && (this.invited.includes(peer) || open.members.some((m) => m.username === peer))) return false
    const sent = open ? await this.invite(peer, name) : await this.create([peer], seed)
    const room = this.room
    if (!sent || !current() || !room || room.closed || (open && room.id !== open.id)) return false
    const host = room.host
    const title = roomLabel(room)
    const now = Date.now()
    await send({
      id: `local_room_${now}`, thread_id: threadId, from: this.me, text: '',
      attachments: [{ kind: 'room', room_id: room.id, host, title }],
      reply_to: null, sent_at: now, edited_at: null, deleted: false,
    })
    return true
  }

  hasChatInvite(id: string, peer: string): boolean {
    const matches = (i: RoomInvite) => i.room_id === id && i.from === peer
    return this.invites.some(matches) || this.deferred.some(matches)
  }

  private forgetInvite(id: string) {
    this.inviteVersion++
    this.invites = this.invites.filter(i => i.room_id !== id)
    this.deferred = this.deferred.filter(i => i.room_id !== id)
  }

  /** Карточка в ЛС сама по себе не даёт права на вход. Другую открытую комнату не покидаем. */
  openFromChat(id: string, peer: string): boolean {
    if (!this.usable || this.busy) return false
    if (this.room?.id === id && !this.room.closed) return true
    if (!this.hasChatInvite(id, peer)) return false
    if (this.roomId) {
      toast.show(roomErrorText('already_open'))
      return false
    }
    void this.accept(id)
    return true
  }

  // ——— вход, выход, операции ———

  async removeMember(id: string, username: string, rev: number) {
    const room = this.room
    if (!this.usable || room?.id !== id || room.closed || room.host !== this.me || username === this.me ||
        !room.members.some(m => m.username === username)) return false
    if (room.rev !== rev || this.confirmed?.rev !== rev || this.pending.length) {
      toast.show(roomErrorText('stale'))
      return false
    }
    const current = this.currentRoom()
    try {
      const next = await roomApi<Room>('POST', `rooms/${encodeURIComponent(id)}/remove`, { username, rev })
      if (!current() || !isRoom(next) || next.id !== id || next.rev !== rev + 1 ||
          next.members.some(m => m.username === username)) return false
      this.onState(next)
      return true
    } catch (e) {
      if (current()) toast.show(e === 'room:not_member' ? roomErrorText('no_user') : entryError(e))
      return false
    }
  }

  async access(id: string, patch?: RoomAccessUpdate): Promise<RoomAccess | null> {
    if (!this.usable || this.room?.id !== id || this.room.closed || this.room.host !== this.me) return null
    const current = this.currentRoom()
    try {
      const state = await roomApi<RoomAccess>(patch ? 'POST' : 'GET', `rooms/${encodeURIComponent(id)}/access`, patch)
      if (!current() || !Number.isSafeInteger(state?.version) || state.version < 0 ||
          typeof state.paused !== 'boolean' || typeof state.password_required !== 'boolean') return null
      return { version: state.version, paused: state.paused, password_required: state.password_required,
        ...(state.can_remove === true ? { can_remove: true } : {}) }
    } catch (e) {
      if (current() && patch) toast.show(entryError(e))
      return null
    }
  }

  cancelEntry() {
    if (!this.entryId || this.busy) return
    this.entryId = null
    void this.load(false)
  }

  async enterWithPassword(id: string, password: string) {
    if (!this.usable || this.busy || this.roomId || this.entryId !== id || !password) return
    const current = this.currentRoom()
    const session = this.currentSession()
    const intent = this.playback.intentVersion
    this.busy = true
    try {
      const joined = await roomApi<Room>('POST', `rooms/${encodeURIComponent(id)}/enter`, { password, transport_version: this.transportVersion })
      if (!current() || this.entryId !== id) return
      if (!isRoom(joined) || joined.id !== id || joined.closed || !joined.members.some(m => m.username === this.me)) {
        throw 'room:not_member'
      }
      this.open(joined, intent)
    } catch (e) {
      if (!current() || this.entryId !== id) return
      toast.show(entryError(e))
      if (e === 'room:closed' || e === 'room:not_member' || e === 'room:entry_paused') {
        this.entryId = null
        void this.load(false)
      }
    } finally {
      if (session()) this.busy = false
    }
  }

  /** Войти в комнату, куда позвали. Свою открытую (я хост) не бросаем — закрыть её надо явно. */
  async accept(roomId: string) {
    if (!this.usable) return
    this.resetIfOtherAccount()
    // Повтор приглашения не сбрасывает принятую ревизию и момент первого запроса.
    if (this.busy || this.roomId === roomId) return
    const cur = this.room
    if (cur && !cur.closed && cur.id !== roomId) {
      if (cur.host === this.me) return void toast.show(t('Сначала закрой свою комнату'))
      this.leave()
    }
    this.entryId = null
    this.forgetInvite(roomId)
    if (this.leaving === roomId) this.leaving = null // передумали выходить
    this.cancelRollback()
    this.cancelJoinTimer()
    this.pending = []
    ++this.roomEpoch
    const current = this.currentRoom()
    this.roomId = roomId
    this.priorBatch = this.capturePersonalBatch()
    roomSelection.enter(roomId)
    this.joinIntent = this.playback.intentVersion
    this.blendRequest = null
    this.confirmed = null
    this.pendingPause = null
    this.room = null
    this.joinTimer = setTimeout(() => this.joinExpired(roomId), JOIN_TTL_MS)
    try {
      await liveSend({ type: 'room.join', transport_version: this.transportVersion, room: roomId })
    } catch (e) {
      if (!current() || this.confirmed) return
      this.cancelJoinTimer()
      this.roomId = null
      toast.show(failText(e))
    }
  }

  /** Ответа на `room.join` нет: комнату не показываем и не ждём (переподключение пришлёт `room.join` снова, если надо). */
  private joinExpired(roomId: string) {
    this.joinTimer = null
    if (this.roomId !== roomId || this.confirmed) return
    this.roomEpoch++
    this.roomId = null
    this.room = null
    toast.show(roomErrorText('timeout'))
  }

  /** «Не сейчас» не отменяет серверное приглашение: до входа его можно принять из переписки. */
  decline(roomId: string) {
    const invite = this.invites.find(i => i.room_id === roomId)
    if (!invite) return
    this.forgetInvite(roomId)
    this.deferred = [...this.deferred, invite]
  }

  private follow(room: Room) {
    // Личная пауза не меняет серверный снимок и не останавливает таймер ведущего.
    this.playback.follow(this.localPaused && room.playing ? { ...room, playing: false,
      ...(room.blend && { blend: { ...room.blend, start_ms: null } }) } : room, this.joinIntent)
  }

  /** Кнопки комнаты и пользовательские команды плеера, включая медиаклавиши. */
  transport(cmd: PlayerCommand | RoomOnlyCommand, context?: string, ms?: number) {
    const room = this.room
    if (!room || room.closed || room.id !== this.roomId || !this.usable ||
        this.owner !== this.me || this.ownerSession !== account.sessionGeneration ||
        (context !== undefined && context !== roomContext(room.id))) return
    if (cmd === 'output-lost' || cmd === 'pause-here') {
      // Смена выхода и таймер сна у хоста не ставят на паузу остальных слушателей.
      this.localPaused = true
      this.follow(room)
      return
    }
    if (cmd === 'seek') {
      if (ms !== undefined && Number.isFinite(ms)) this.op({ type: 'seek', position_ms: Math.max(0, Math.round(ms)) })
      return
    }
    if (cmd === 'next' || cmd === 'prev') return this.op({ type: cmd })
    const pause = cmd === 'pause' || (cmd === 'toggle' && room.playing && !this.localPaused)
    if (this.localPaused && !pause) {
      this.localPaused = false
      this.follow(room)
      this.playback.resyncNow()
      return
    }
    if (room.host === this.me) {
      this.op(pause ? { type: 'pause', position_ms: anchorPosition(room, this.now()) } : { type: 'play' })
    } else if (pause && !this.localPaused) {
      this.localPaused = true
      this.follow(room)
    }
  }

  /** «Синхронизировать» у слушателя: плеер встаёт на якорь комнаты сразу (`RoomPlayback.resyncNow`); вне комнаты — ничего. */
  resyncNow() {
    if (!this.room || this.room.closed) return
    this.playback.resyncNow()
  }

  /** Фоновый выход при переходе в другую комнату. Явный выход из пульта идёт через op. */
  leave() {
    const id = this.roomId
    this.clear()
    if (!id) return
    this.leaving = id
    void this.sendLeave()
  }

  /** `room.leave`, пока выход не подтверждён: нет связи — сказать, дальше повторит `onConnected`. */
  private async sendLeave() {
    const id = this.leaving
    if (!id) return
    const current = this.currentSession()
    await liveSend({ type: 'room.leave', room: id }).catch((e) => {
      if (current() && this.leaving === id) toast.show(failText(e))
    })
  }

  /** Действие участника: предсказание сразу, отправка — сервер скажет `room.state` или `room.error`. */
  op(op: RoomOp) {
    const cur = this.room
    const id = this.roomId
    if (!cur || !id || !this.usable || this.owner !== this.me || this.ownerSession !== account.sessionGeneration) return
    if (op.type === 'close' || op.type === 'leave') {
      // До подтверждения сохраняем пульт, личную паузу и возможность повтора.
      const host = cur.host === this.me
      if (this.closing !== null || (host ? op.type !== 'close' : op.type !== 'leave')) return
      const current = this.currentRoom()
      const timer = setTimeout(() => {
        this.closing = null
        if (current()) {
          toast.show(roomErrorText('timeout'))
          void this.sendJoin()
        }
      }, PREDICT_TTL_MS)
      this.closing = timer
      const message = op.type === 'leave'
        ? { type: 'room.leave', room: id }
        : { type: 'room.op', room: id, op, client_rev: cur.rev }
      void liveSend(message).catch(e => {
        if (!current() || this.closing !== timer) return
        this.cancelClose()
        toast.show(failText(e))
      })
      return
    }
    if (op.type === 'suggest') return void this.suggest(op.ref)
    const awaitServer = op.type === 'leader.set' || op.type === 'dj.set' || op.type === 'queue.editor.set' ||
      op.type === 'queue.vote' || op.type === 'queue.ready'
    if ((awaitServer || op.type === 'queue.clear' || op.type === 'speed.set') && (this.pending.length || cur.rev !== this.confirmed?.rev)) {
      return void toast.show(roomErrorText('stale'))
    }
    const res = applyOp(cur, this.me, op, this.now(), Number.MAX_SAFE_INTEGER)
    if (!res.ok) {
      if (res.error !== 'noop') toast.show(roomErrorText(res.error))
      return
    }
    // Роли, голоса и готовность показываем только после подтверждения сервера.
    if (awaitServer) {
      const current = this.currentRoom()
      void liveSend({ type: 'room.op', room: id, op, client_rev: cur.rev }).catch(e => {
        if (current() && this.confirmed?.rev === cur.rev) toast.show(failText(e))
      })
      this.cancelRollback()
      this.rollback = setTimeout(() => {
        if (current() && this.confirmed?.rev === cur.rev) void this.sendJoin()
      }, PREDICT_TTL_MS)
      return
    }
    if (op.type === 'pause') this.pendingPause = { baseRev: this.confirmed?.rev ?? cur.rev, rejected: false }
    if (op.type === 'play' || op.type === 'queue.clear') this.pendingPause = null
    this.pending = [...this.pending, op]
    this.room = res.room
    this.follow(res.room)
    this.scheduleAdvance()
    this.cancelRollback()
    this.rollback = setTimeout(() => {
      // Не запускаем звук по старому снимку, пока ждём ответ на общую паузу.
      if (this.pendingPause) void this.sendJoin()
      else this.revert()
    }, PREDICT_TTL_MS)
    const current = this.currentRoom()
    liveSend({ type: 'room.op', room: id, op, client_rev: cur.rev }).catch((e) => {
      if (!current() || !this.pending.includes(op)) return
      toast.show(failText(e))
      // Ответ мог потеряться после принятия паузы. Старый снимок playing
      // не даёт права включать звук даже при сбое более ранней отправки.
      if (this.pendingPause && this.room?.playing === false) {
        void this.sendJoin()
        return
      }
      this.revert()
    })
  }

  private revert() {
    this.cancelRollback()
    this.pendingPause = null
    this.pending = []
    if (this.confirmed) this.adopt(this.confirmed)
  }

  /** Лидер: трек доиграл по часам сервера — `next`. Таймер ставим на каждое новое состояние и когда пришла длительность. */
  private scheduleAdvance() {
    this.cancelAdvance()
    const room = this.room
    if (!room || room.closed || !room.playing || room.leader !== this.me || room.pos + 1 >= room.queue.length ||
        this.pending.length || this.confirmed?.rev !== room.rev) return
    const duration = room.blend?.stage === 'armed' ? room.blend.a_end_ms :
      this.tracks.get(room.queue[room.pos].ref)?.duration_ms ?? 0
    const key = `${room.id}:${room.rev}:${room.pos}`
    if (!duration || (key === this.advancedKey && room.blend?.stage !== 'armed')) return
    const now = this.now()
    const remaining = Math.max(0, duration - anchorPosition(room, now))
    const wait = key === this.advancedKey ? 3000 :
      Math.max(0, room.anchor.server_ts_ms - now) + Math.ceil(remaining * 100 / Math.round(roomSpeed(room) * 100))
    const current = this.currentRoom()
    this.advanceTimer = setTimeout(() => { if (current()) this.advance(key) }, wait)
  }

  private advance(key: string) {
    this.advanceTimer = null
    const room = this.room
    if (!room || room.closed || !room.playing || room.leader !== this.me || this.pending.length || this.confirmed?.rev !== room.rev || `${room.id}:${room.rev}:${room.pos}` !== key) return
    this.advancedKey = key
    if (room.blend?.stage === 'armed') {
      this.sendBlend(room, { type: 'blend.finish', id: room.blend.id })
      // Не знаем, дошла ли команда. Тот же номер ревизии исключает второе продвижение.
      const current = this.currentRoom()
      this.advanceTimer = setTimeout(() => {
        if (!current() || this.advancedKey !== key) return
        this.advancedKey = ''
        this.scheduleAdvance()
      }, 3000)
    } else this.op({ type: 'next' })
  }

  private cancelBatchConfirm() {
    if (this.batchConfirmId !== undefined) confirm.answer(false, this.batchConfirmId)
    this.batchConfirmId = undefined
  }

  private capturePersonalBatch() {
    const privacy = privateSession.mark()
    const input = privacy === null ? null : this.playback.personalBatch()
    return input && privacy !== null ? { input, privacy } : null
  }

  /** Capture the room before a menu's asynchronous playlist lookup. No local fallback after a switch. */
  batchTarget(): RoomBatchTarget {
    const id = this.roomId ?? '', current = this.currentRoom(), privacy = privateSession.mark()
    return { id, valid: () => !!id && current() && this.roomId === id &&
      this.room?.id === id && !this.room.closed && this.room.members.some(m => m.username === this.me) &&
      privateSession.publicSince(privacy) }
  }

  async submitPersonalBatch() {
    const input = this.personalBatch
    if (input) await this.confirmBatch(input, this.batchTarget())
  }

  async submitPlaylistBatch(tracks: Track[], target: RoomBatchTarget) {
    await this.confirmBatch(batchInput(tracks), target)
  }

  private async confirmBatch(input: BatchInput, target: RoomBatchTarget) {
    if (!target.valid() || !this.batchProtocol) return void toast.show(roomErrorText('incompatible'))
    if (this.batchBusy || this.batchAttempt) return void toast.show(t('Сначала заверши предыдущую передачу.'))
    const room = this.room!
    if (this.pending.length || this.confirmed?.rev !== room.rev) return void toast.show(roomErrorText('stale'))
    if (!input.refs.length) return void toast.show(t('В плейлисте нет треков'))
    const mode = canEditQueue(room, this.me) ? 'append' : 'propose'
    if (input.tooLong || (mode === 'append' && room.queue.length + input.refs.length > ROOM_QUEUE_MAX)) {
      return void toast.show(t('В очереди комнаты недостаточно места для всех треков.'))
    }
    const rev = room.rev
    this.batchBusy = true
    try {
      const answer = confirm.ask({
        title: mode === 'append' ? t('В очередь комнаты') : t('Предложить в комнату'),
        text: t('Передать {n} треков в комнату? Текущий трек не изменится.', { n: input.refs.length }) +
          (input.skipped ? ' ' + t('Локальные и недоступные треки останутся на устройстве. Пропущено {n}.', { n: input.skipped }) : ''),
        yes: t('Отправить'), no: t('Отмена'),
        preview: { title: t('Моя очередь'), lines: [...input.refs], scroll: true },
      })
      const confirmId = this.batchConfirmId = confirm.current?.id
      const yes = await answer
      if (this.batchConfirmId === confirmId) this.batchConfirmId = undefined
      if (!yes || !target.valid()) return
      if (this.room?.rev !== rev || this.confirmed?.rev !== rev || this.pending.length ||
          (canEditQueue(this.room, this.me) ? 'append' : 'propose') !== mode) {
        return void toast.show(roomErrorText('stale'))
      }
      const attempt: BatchAttempt = { room: target.id, rev, mode, request: crypto.randomUUID(), refs: [...input.refs] }
      this.batchAttempt = { attempt, target }
      await this.runBatch()
    } finally {
      if (target.valid()) this.batchBusy = false
    }
  }

  async retryBatch() {
    if (this.batchBusy || !this.batchRetry) return
    this.batchBusy = true
    const saved = this.batchAttempt
    try { await this.runBatch() }
    finally { if (saved?.target.valid()) this.batchBusy = false }
  }

  private async runBatch() {
    const saved = this.batchAttempt
    if (!saved) return
    try {
      const result = await sendBatch(saved.attempt, (path, body) => roomApi('POST', path, body),
        () => this.batchAttempt === saved && saved.target.valid())
      if (!result || this.batchAttempt !== saved || !saved.target.valid()) return
      if (!isRoom(result.room)) throw new Error('room:queue_incomplete')
      this.batchAttempt = null
      this.onState(result.room)
      if (result.status === 'appended' || result.status === 'accepted') toast.show(t('Треки добавлены в очередь'))
      else if (result.status === 'proposed') toast.show(t('Предложение отправлено'))
      else toast.show(t('Предложение уже закрыто.'))
    } catch (e) {
      if (this.batchAttempt !== saved || !saved.target.valid()) return
      const code = (e instanceof Error ? e.message : String(e)).replace(/^room:/, '')
      // Definitive server rejection cannot have committed this request. A lost
      // reply may have committed; keep the immutable request for explicit retry.
      if (['stale','full','forbidden','bad_queue','queue_changed','not_member','closed','queue_busy','not_found'].includes(code)) {
        this.batchAttempt = null
        toast.show(code === 'full' ? t('В очереди комнаты недостаточно места для всех треков.') : failText(e))
      } else toast.show(t('Не удалось подтвердить передачу. Повтори тот же запрос.'))
    }
  }

  async refreshProposals() {
    const target = this.batchTarget()
    if (!target.valid() || !this.batchProtocol || this.room?.host !== this.me) { this.proposals = []; return }
    if (this.proposalLoading) return
    this.proposalLoading = true
    const request = ++this.proposalRequest
    const result = await roomApi<BatchProposal[]>('GET', `rooms/${encodeURIComponent(target.id)}/queue/proposals`).catch(() => null)
    if (request === this.proposalRequest) this.proposalLoading = false
    if (!target.valid() || request !== this.proposalRequest || this.room?.host !== this.me) return
    if (!Array.isArray(result) || result.length > 8 || result.some(p => !p || typeof p.id !== 'string' ||
      !/^[0-9a-f]{32}$/.test(p.id) || typeof p.by !== 'string' || !Array.isArray(p.refs) ||
      p.refs.length !== p.count || p.count < 1 || p.count > ROOM_QUEUE_MAX || p.refs.some(ref => typeof ref !== 'string'))) {
      this.proposals = []
      return
    }
    this.proposals = result
  }

  async resolveBatch(proposal: BatchProposal, accept: boolean) {
    const target = this.batchTarget(), room = this.room
    if (!target.valid() || !room || room.host !== this.me || this.batchBusy ||
        !this.proposals.some(p => p.id === proposal.id) || this.confirmed?.rev !== room.rev || this.pending.length) return
    if (accept && room.queue.length + proposal.count > ROOM_QUEUE_MAX) return void toast.show(t('В очереди комнаты недостаточно места для всех треков.'))
    this.batchBusy = true
    try {
      const result = await roomApi<BatchReply>('POST', `rooms/${encodeURIComponent(room.id)}/queue/resolve`,
        { proposal: proposal.id, accept, rev: room.rev })
      if (!target.valid() || !isRoom(result?.room) || result.room.id !== room.id ||
          result.status !== (accept ? 'accepted' : 'rejected')) return
      this.onState(result.room)
      await this.refreshProposals()
    } catch (e) {
      if (target.valid()) toast.show(failText(e))
    } finally {
      if (target.valid()) this.batchBusy = false
    }
  }

  /** Предложить трек лидеру и диджеям (состояние комнаты не меняет). */
  async suggest(ref: string) {
    const id = this.roomId
    if (!id) return
    try {
      await liveSend({ type: 'room.suggest', room: id, ref })
      toast.show(t('Предложение отправлено'))
    } catch (e) {
      toast.show(failText(e))
    }
  }

  /** Предложение разобрано: в очередь (если могу) или просто убрать. */
  resolveSuggestion(s: RoomSuggestion, toQueue: boolean) {
    this.suggestions = this.suggestions.filter((x) => x !== s)
    if (toQueue) this.op({ type: 'queue.add', ref: s.ref })
    this.trimDisplay()
  }

  private nameOf(username: string): string {
    return this.room?.members.find((m) => m.username === username)?.display_name || username
  }

  // ——— треки очереди ———

  private trimDisplay() {
    // Long-running rooms can replace their queue indefinitely: retain only
    // metadata and request bookkeeping for the current queue/suggestions.
    const keep = new Set([...(this.room?.queue.map(q => q.ref) ?? []), ...this.suggestions.map(s => s.ref)])
    const next = new Map([...this.displayTracks].filter(([ref]) => keep.has(ref)))
    if (next.size !== this.displayTracks.size) this.displayTracks = next
    for (const ref of this.displayWanted) if (!keep.has(ref)) this.displayWanted.delete(ref)
    for (const ref of this.displayAsked) if (!keep.has(ref)) this.displayAsked.delete(ref)
  }

  private displayContains(ref: string) {
    return !!this.room && this.room.id === this.roomId && this.owner === this.me && this.ownerSession === account.sessionGeneration &&
      (this.room.queue.some(q => q.ref === ref) || this.suggestions.some(s => s.ref === ref))
  }

  /** Only request metadata for visible rows / current and next, never for a foreign ref. */
  requestDisplay(refs: readonly string[]) {
    if (!this.usable || !this.room) return
    for (const ref of refs) {
      if (roomYtRef(ref) && this.displayContains(ref) && !this.displayAsked.has(ref) && !this.displayTracks.has(ref)) this.displayWanted.add(ref)
    }
    this.pumpDisplay()
  }

  private pumpDisplay() {
    if (this.displayBusy || !this.usable || !this.room) return
    for (const ref of this.displayWanted) {
      if (!this.displayContains(ref) || this.displayAsked.has(ref) || this.displayTracks.has(ref) || localRoomTitle(ref, this.tracks.get(ref))) this.displayWanted.delete(ref)
    }
    const batch = [...this.displayWanted].slice(0, ROOM_DISPLAY_CHUNK)
    if (!batch.length) return
    const current = this.currentRoom(), flight = ++this.displayFlight
    for (const ref of batch) { this.displayWanted.delete(ref); this.displayAsked.add(ref) }
    this.displayBusy = true
    void (async () => {
      // A local, bounded cache read is cheap and does not wait for the full
      // room queue's normal playback hydration (which may have 1000 rows).
      const cached = await api.cachedTracks(batch).catch(() => [] as Track[])
      if (!current()) return
      const found = new Map<string, RoomTrackDisplay>()
      const add = (rows: readonly unknown[], requested: readonly string[]) => {
        for (const row of rows) {
          if (!row || typeof row !== 'object' || !('ref' in row) || typeof row.ref !== 'string' || !requested.includes(row.ref) || !this.displayContains(row.ref)) continue
          const safe = checkedRoomDisplay(row.ref, row)
          if (safe) found.set(safe.ref, safe)
        }
      }
      if (Array.isArray(cached)) add(cached, batch)
      const missing = batch.filter(ref => this.displayContains(ref) && !found.has(ref) && !localRoomTitle(ref, this.tracks.get(ref)))
      if (missing.length) {
        const rows = await api.roomTrackDisplay(missing).catch(() => [] as RoomTrackDisplay[])
        if (!current()) return
        if (Array.isArray(rows)) add(rows, missing)
      }
      const next = new Map(this.displayTracks)
      for (const [ref, card] of found) if (this.displayContains(ref)) next.set(ref, card)
      this.displayTracks = next
    })().catch(() => {}).finally(() => {
      if (flight !== this.displayFlight) return
      this.displayBusy = false
      if (!current()) {
        // A temporary connection loss may leave the same room open. Let its
        // next accepted snapshot retry this canceled batch, not a stale result.
        for (const ref of batch) if (this.displayContains(ref)) {
          this.displayAsked.delete(ref); this.displayWanted.add(ref)
        }
        return
      }
      this.pumpDisplay()
    })
  }

  /** Карточка трека: кэш, потом сервис. */
  async track(ref: string): Promise<Track | null> {
    const current = this.currentRoom()
    const known = this.tracks.get(ref)
    if (known) return known
    const cached = await api.cachedTracks([ref]).catch(() => [] as Track[])
    if (!current()) return null
    let found = cached.find((x) => x.ref === ref && x.title)
    if (!found) found = (await api.fillTracks([ref]).catch(() => ({ tracks: [] as Track[] }))).tracks.find((x) => x.ref === ref && x.title)
    if (!current()) return null
    if (found) this.remember([found])
    return found ?? null
  }

  private remember(list: readonly Track[]) {
    const next = new Map(this.tracks)
    for (const tr of list) next.set(tr.ref, tr)
    this.tracks = next
    this.scheduleAdvance() // могла прийти длительность играющего трека
  }

  /** Недостающие карточки очереди — пачками: из кэша, остальное у сервиса (плеер ждёт их через `track`). */
  private async fillTracks(refs: string[]) {
    const need = [...new Set(refs)].filter((r) => !this.tracks.has(r) && !this.asking.has(r))
    if (!need.length) return
    const asking = this.asking, current = this.currentRoom()
    need.forEach((r) => asking.add(r))
    try {
      for (let i = 0; i < need.length; i += FILL_CHUNK) {
        const chunk = need.slice(i, i + FILL_CHUNK)
        const cached = await api.cachedTracks(chunk).catch(() => [] as Track[])
        if (!current()) return
        const have = cached.filter((x) => x.title)
        this.remember(have)
        const left = chunk.filter((r) => !have.some((x) => x.ref === r))
        if (left.length) {
          const result = await api.fillTracks(left).catch(() => ({ tracks: [] as Track[] }))
          if (!current()) return
          this.remember(result.tracks.filter((x) => x.title))
        }
      }
    } finally {
      need.forEach((r) => asking.delete(r))
    }
  }
}

export const roomLive = new RoomLive()
