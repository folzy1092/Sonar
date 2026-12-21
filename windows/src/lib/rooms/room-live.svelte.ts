// Живая комната совместного прослушивания (docs/ROOMS.md, API.md «Комнаты»; порт ↔ iOS `ios/Sonar/Core/Rooms/RoomLive.swift` (правила менять в обоих местах), сервер `api/rooms.py`).
// REST — создать, позвать, найти мою открытую комнату (`room_api` в Rust: узкий белый список путей); игра — тот же
// сокет `WS /api/live`, что у личных сообщений: события `room.*` приходят как `live-event`, отправка — `live_send`.
// Сервер — источник истины. Своё действие показываем сразу как предсказание (`applyOp` ядра) и держим в очереди
// неподтверждённых (`pending`); настоящее состояние принимаем только по `room.state` с бо́льшим `rev` — не новее
// последнего снимка, он ничего не трогает. `rev` растёт на 1 за принятую операцию, поэтому новый снимок «съедает» столько
// наших операций, на сколько вырос `rev`, кроме паузы при играющем снимке. `room.error` или тишина дольше
// `PREDICT_TTL_MS` откатывают на последний снимок сервера (пауза при таймауте ждёт сверки). Оборвалась связь — по `live-state` шлём `room.join` заново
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
import { listen, type UnlistenFn } from '@tauri-apps/api/event'
import { invoke } from '@tauri-apps/api/core'
import { isTauri } from '../tauri'
import { account } from '../account.svelte'
import { offline } from '../offline.svelte'
import { toast } from '../toast.svelte'
import { t } from '../i18n.svelte'
import { api, type Track } from '../api'
import { dmLive } from '../dm/dm-live.svelte'
import type { DMMessage } from '../dm/dm-core'
import { isLocalRef, isTrackRef } from '../services'
import { router } from '../../app/router.svelte'
import { anchorPosition, applyOp, type Room, type RoomOp } from './room-core'
import { CLOCK_SAMPLES, clockOffset, serverTime, type ClockEstimate, type ClockSample } from './room-sync'
import type { RoomCommand } from '../../player/player.svelte'
import { windowsRoomText } from './windows-copy'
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

const isRoom = (v: unknown): v is Room =>
  !!v && typeof v === 'object' && typeof (v as Room).id === 'string' && Array.isArray((v as Room).members) && Array.isArray((v as Room).queue) && typeof (v as Room).rev === 'number'

const isInvite = (v: unknown): v is RoomInvite =>
  !!v && typeof v === 'object' && typeof (v as RoomInvite).room_id === 'string' && typeof (v as RoomInvite).from === 'string'

const roomApi = <T>(method: 'GET' | 'POST', path: string, body?: unknown): Promise<T> =>
  isTauri ? invoke<T>('room_api', { method, path, body: body ?? null }) : Promise.reject(new Error('no_live'))

const liveSend = (msg: Record<string, unknown>): Promise<void> => invoke<void>('live_send', { msg })

/** Другу нужен трек из каталога, а не ссылка на файл с нашего компьютера. */
export function shareableTrack(track?: Track | null): Track | null {
  return track?.available && track.ref.length <= 200 && isTrackRef(track.ref) && !isLocalRef(track.ref) ? track : null
}

export function roomLabel(room: Room): string {
  const host = room.members.find(m => m.username === room.host)
  return t('Комната') + ' · ' + (host?.display_name || room.host)
}

class RoomLive {
  /** Что показываем: снимок сервера или наше предсказание поверх него. */
  room = $state<Room | null>(null)
  localPaused = $state(false)
  invites = $state<RoomInvite[]>([])
  /** Кого зовём из ЛС или списка друзей. При входе друга отметка больше не нужна. */
  inviting = $state<string[]>([])
  invited = $state<string[]>([])
  private firstTrack: Track | null = null
  private offlineEpoch = 0
  suggestions = $state<RoomSuggestion[]>([])
  limit = $state<RoomLimit>(DEFAULT_LIMIT)
  /** Карточки треков очереди (ref → трек), дозаполняются по мере прихода состояния. */
  tracks = $state(new Map<string, Track>())
  loaded = $state(false)
  /** Запрос списка упал (сервер не ответил) — экран пишет «нет связи», а не вечное «Загружаю…». */
  loadFailed = $state(false)
  busy = $state(false)
  joining = $state(false)
  closing = $state(false)
  private closeTimer: ReturnType<typeof setTimeout> | null = null
  private roomVersion = 0
  clock = $state<ClockEstimate | null>(null)

  private roomId: string | null = null
  private confirmed: Room | null = null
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
  private rollback: ReturnType<typeof setTimeout> | null = null
  private timer: ReturnType<typeof setInterval> | null = null
  private offs: UnlistenFn[] = []
  private asking = new Set<string>()
  private playback = new RoomPlayback({ resolve: (ref) => this.track(ref), serverNow: () => this.now(), command: (cmd) => this.command(cmd) })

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
    if (this.owner === this.me) return
    this.owner = this.me
    this.clear()
    this.leaving = null
    this.invites = []
    this.deferred = []
    this.inviteVersion++
    this.loaded = false
    this.loadFailed = false
  }

  /** Забыть текущую комнату (вышли, закрыли, сменили аккаунт); плеер останавливаем. */
  private clear() {
    this.roomVersion++
    this.cancelClose()
    this.localPaused = false
    this.roomId = null
    this.inviting = []
    this.invited = []
    this.firstTrack = null
    this.confirmed = null
    this.room = null
    this.suggestions = []
    this.pending = []
    this.cancelRollback()
    this.cancelJoinTimer()
    this.cancelAdvance()
    this.playback.stop()
  }

  private cancelClose() {
    if (this.closeTimer) clearTimeout(this.closeTimer)
    this.closeTimer = null
    this.closing = false
  }

  private finishRoom(code: 'closed' | 'not_member' | 'left') {
    this.clear()
    router.forgetRoom(dmLive.active)
    toast.show(code === 'left' ? windowsRoomText('Ты вышел из комнаты') : roomErrorText(code))
  }

  private cancelJoinTimer() {
    this.joining = false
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
    if (!isTauri || this.offs.length) return
    this.offs = [
      await listen<Record<string, unknown>>('live-event', (e) => this.onLive(e.payload)),
      await listen<boolean>('live-state', (e) => e.payload && this.onConnected()),
    ]
    // вышли из аккаунта или включили офлайн — комнаты у нас больше нет, плеер отпускаем
    this.stopWatch ??= $effect.root(() => {
      $effect(() => {
        if (!this.usable) untrack(() => this.syncUsable())
      })
    })
    if (this.usable) void this.load()
  }

  /** Экран «Сообщество» открыт: запасной опрос, пока живого соединения нет или список так и не загрузился. */
  start() {
    void this.load()
    this.timer ??= setInterval(async () => {
      const live = await invoke<boolean>('live_connected').catch(() => false)
      if (!live || !this.loaded) void this.load()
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
    this.invites = []
    this.deferred = []
    this.loaded = false
    this.clear()
  }

  private currentSession() {
    const owner = this.me, session = account.sessionGeneration, epoch = this.offlineEpoch
    return () => this.usable && this.me === owner && account.sessionGeneration === session && this.offlineEpoch === epoch
  }

  private onConnected() {
    if (!this.usable) return
    void this.measureClock()
    void this.sendJoin()
    void this.sendLeave()
    void this.load()
  }

  private async measureClock() {
    for (let i = 0; i < CLOCK_SAMPLES; i++) {
      if (i) await new Promise((r) => setTimeout(r, PING_GAP_MS))
      await liveSend({ type: 'ping', t0: Date.now() }).catch(() => {})
    }
  }

  private async sendJoin() {
    if (!this.roomId || this.roomId === this.leaving) return
    await liveSend({ type: 'room.join', room: this.roomId }).catch(() => {}) // связи нет — уйдёт по `live-state`
  }

  private onLive(ev: Record<string, unknown>) {
    if (!this.usable) return this.syncUsable()
    this.resetIfOtherAccount()
    switch (ev.type) {
      case 'pong':
        return this.onPong(ev)
      case 'room.state':
        this.onState(ev.room)
        // Подтверждение room.join может прийти с той же rev, что и POST /rooms.
        if (this.firstTrack && isRoom(ev.room) && ev.room.id === this.roomId && this.room?.host === this.me) {
          const track = this.firstTrack
          this.firstTrack = null
          if (!this.room.queue.length) {
            this.remember([track])
            this.op({ type: 'queue.add', ref: track.ref })
          }
        }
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

  private onState(snapshot: unknown) {
    if (!isRoom(snapshot)) return
    if (snapshot.id === this.leaving) return this.onLeaveState(snapshot)
    if (snapshot.id !== this.roomId) return
    this.cancelJoinTimer()
    const base = this.confirmed
    // не новее последнего снимка — это повтор или опоздавший: наше предсказание и таймер отката не трогаем
    if (base && base.id === snapshot.id && snapshot.rev <= base.rev) return
    if (snapshot.closed) return this.finishRoom('closed')
    if (!snapshot.members.some((m) => m.username === this.me)) return this.finishRoom('not_member')
    // `rev` растёт на 1 за принятую операцию: сервер принял столько наших, на сколько вырос `rev`; остальные — поверх
    const taken = base ? snapshot.rev - base.rev : 0
    this.confirmed = snapshot
    // Чужое добавление в очередь тоже меняет rev. Оно не подтверждает нашу паузу.
    const pause = this.pending.findIndex((op) => op.type === 'pause')
    const waiting = pause >= 0 && snapshot.playing
    this.pending = this.pending.slice(waiting ? Math.min(taken, pause) : taken)
    if (!this.pending.length) this.cancelRollback()
    this.adopt(this.predicted())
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
    this.invited = this.invited.filter((name) => !room.members.some((m) => m.username === name))
    void this.fillTracks(room.queue.map((q) => q.ref))
    this.playback.follow(room, this.localPaused)
    this.scheduleAdvance()
  }

  private onError(roomId: unknown, code: unknown) {
    if (typeof code !== 'string' || typeof roomId !== 'string') return
    if (roomId === this.leaving) {
      if (code === 'closed' || code === 'not_member') return this.confirmLeave()
      this.leaving = null
    }
    if (roomId !== this.roomId) return
    if (code === 'closed' || code === 'not_member') return this.finishRoom(code)
    this.cancelClose()
    toast.show(roomErrorText(code))
    this.cancelRollback()
    this.cancelJoinTimer()
    this.pending = []
    const known = this.confirmed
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
    if (snapshot.closed || !snapshot.members.some((m) => m.username === this.me)) this.confirmLeave()
  }

  private confirmLeave() {
    const id = this.leaving
    this.leaving = null
    if (id && id === this.roomId) this.finishRoom('left')
    else this.roomVersion++
  }

  private onSuggested(ev: Record<string, unknown>) {
    if (ev.room !== this.roomId || typeof ev.by !== 'string' || typeof ev.ref !== 'string') return
    const known = this.suggestions.some((s) => s.by === ev.by && s.ref === ev.ref)
    if (known) return
    this.suggestions = [...this.suggestions, { by: ev.by, ref: ev.ref }].slice(-SUGGESTIONS_MAX)
    void this.fillTracks([ev.ref])
    toast.show(t('{name} предлагает трек в комнату', { name: this.nameOf(ev.by) }))
  }

  private onInvite(ev: Record<string, unknown>) {
    if (typeof ev.room_id !== 'string' || typeof ev.from !== 'string') return
    const id = ev.room_id
    const from = ev.from
    this.forgetInvite(id)
    this.invites = [...this.invites, { room_id: id, from }]
    toast.show(t('{name} зовёт тебя в комнату', { name: from }), 8000, {
      label: t('Войти'),
      run: () => {
        router.go('social')
        void this.accept(id)
      },
    })
  }

  // ——— REST ———

  /** Моя открытая комната и приглашения; лимиты мест — раз за запуск. */
  async load() {
    if (!this.usable) return
    this.resetIfOtherAccount()
    const current = this.currentSession()
    const version = ++this.inviteVersion
    const roomVersion = this.roomVersion
    const [mine] = await Promise.all([
      roomApi<{ rooms: Room[]; invites: RoomInvite[] }>('GET', 'rooms').catch(() => null),
      this.loadLimit(),
    ])
    if (!current()) return
    if (!mine) {
      this.loadFailed = true
      return
    }
    const rooms = Array.isArray(mine.rooms) ? mine.rooms.filter(isRoom) : []
    // В пути могло прийти более новое room.invite, либо человек уже нажал «Войти».
    if (version === this.inviteVersion) {
      const invites = Array.isArray(mine.invites) ? mine.invites.filter(isInvite) : []
      this.deferred = this.deferred.filter(d => invites.some(i => i.room_id === d.room_id && i.from === d.from))
      this.invites = invites.filter(i => !this.deferred.some(d => d.room_id === i.room_id))
    }
    // Между GET и ответом могла завершиться комната или начаться новый вход.
    this.loaded = true
    this.loadFailed = false
    if (this.roomVersion !== roomVersion) return
    // в моих открытых комнатах той, из которой выходим, уже нет — выход состоялся
    if (this.leaving && Array.isArray(mine.rooms) && mine.rooms.every(isRoom) && !rooms.some((r) => r.id === this.leaving && !r.closed)) this.confirmLeave()
    const open = rooms.find((r) => !r.closed && r.id !== this.leaving)
    if (!this.roomId && open && !this.room && !this.busy) {
      this.open(open)
    } else if (this.roomId) {
      const fresh = rooms.find((r) => r.id === this.roomId)
      // живого соединения нет — снимок из REST (тот же `rev`-фильтр)
      if (fresh) this.onState(fresh)
    }
  }

  private limitLoaded = false

  private async loadLimit() {
    if (this.limitLoaded) return
    const cfg = await roomApi<{ room_limit?: Partial<RoomLimit> }>('GET', 'config').catch(() => null)
    if (!cfg) return
    this.limitLoaded = true
    const { free, deep } = cfg.room_limit ?? {}
    if (Number.isInteger(free) && Number.isInteger(deep)) this.limit = { free: free as number, deep: deep as number }
  }

  /** Принять комнату с сервера как свою и подписаться на неё по сокету. */
  private open(room: Room, first?: Track | null) {
    this.clear()
    this.forgetInvite(room.id)
    this.firstTrack = shareableTrack(first)
    this.roomId = room.id
    this.confirmed = room
    this.adopt(room)
    void this.sendJoin()
  }

  /** Новая комната (я — хост). `invite` — ники друзей: все проверяются до создания. → удалось ли. */
  async create(invite: string[] = [], first?: Track | null): Promise<boolean> {
    if (!this.usable || this.busy || this.roomId) return false
    const current = this.currentSession()
    this.busy = true
    try {
      const room = await roomApi<Room>('POST', 'rooms', { invite })
      if (!current() || !isRoom(room) || room.closed || room.host !== this.me) return false
      this.open(room, first)
      this.invited = [...invite]
      return true
    } catch (e) {
      if (current()) toast.show(failText(e))
      return false
    } finally {
      this.busy = false
    }
  }

  /** Позвать друга в текущую комнату. */
  async invite(username: string, name = username): Promise<boolean> {
    const id = this.roomId
    if (!id || !this.usable || this.inviting.includes(username)) return false
    const current = this.currentSession()
    this.inviting = [...this.inviting, username]
    try {
      const r = await roomApi<{ sent: boolean }>('POST', `rooms/${encodeURIComponent(id)}/invite`, { username })
      if (!current() || this.roomId !== id) return false
      if (r.sent && !this.invited.includes(username) && !this.room?.members.some((m) => m.username === username)) {
        this.invited = [...this.invited, username]
      }
      toast.show(r.sent ? t('{name} позван в комнату', { name }) : t('{name} уже в комнате', { name }))
      return r.sent
    } catch (e) {
      if (current() && this.roomId === id) toast.show(failText(e))
      return false
    } finally {
      if (this.roomId === id) this.inviting = this.inviting.filter((u) => u !== username)
    }
  }

  /** Карточка уходит в исходный диалог только после серверного приглашения, отдельно от черновика. */
  async inviteFromChat(
    threadId: string, peer: string, name: string, first: Track | null,
    send: (m: DMMessage) => void | boolean | Promise<boolean | void>,
  ): Promise<boolean> {
    if (!this.usable || this.busy || !peer || !threadId || peer === this.me || threadId.startsWith('g:')) return false
    const current = this.currentSession()
    const open = this.room && !this.room.closed ? this.room : null
    if (open && (this.invited.includes(peer) || open.members.some((m) => m.username === peer))) return false
    const sent = open ? await this.invite(peer, name) : await this.create([peer], first)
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
    if (!this.usable || this.busy || this.joining) return false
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

  /** Войти в комнату, куда позвали. Свою открытую (я хост) не бросаем — закрыть её надо явно. */
  async accept(roomId: string) {
    if (!this.usable || this.busy || this.joining) return
    const cur = this.room
    if (cur && cur.id === roomId && this.leaving !== roomId) return
    if (cur && !cur.closed && cur.id !== roomId) {
      if (cur.host === this.me) return void toast.show(t('Сначала закрой свою комнату'))
      this.leave()
      this.clear() // подтверждение старого выхода не затрагивает новый вход
    }
    this.forgetInvite(roomId)
    if (this.leaving === roomId) {
      this.leaving = null // передумали выходить
      this.cancelClose()
    }
    this.cancelRollback()
    this.cancelJoinTimer()
    this.pending = []
    this.roomVersion++
    this.roomId = roomId
    this.confirmed = null
    this.room = null
    this.joining = true
    this.joinTimer = setTimeout(() => this.joinExpired(roomId), JOIN_TTL_MS)
    try {
      await liveSend({ type: 'room.join', room: roomId })
    } catch (e) {
      if (this.roomId !== roomId || this.confirmed) return
      this.cancelJoinTimer()
      this.roomId = null
      toast.show(failText(e))
    }
  }

  /** Ответа на `room.join` нет: комнату не показываем и не ждём (переподключение пришлёт `room.join` снова, если надо). */
  private joinExpired(roomId: string) {
    this.cancelJoinTimer()
    if (this.roomId !== roomId || this.confirmed) return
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

  /** «Синхронизировать» у слушателя: плеер встаёт на якорь комнаты сразу (`RoomPlayback.resyncNow`); вне комнаты — ничего. */
  resyncNow() {
    if (!this.room || this.room.closed) return
    this.playback.resyncNow()
  }

  /** Выход гостя. Хост завершает комнату отдельной командой после подтверждения. */
  leave() {
    const id = this.roomId
    if (!id || !this.room || this.room.host === this.me || this.closing) return
    this.roomVersion++
    this.leaving = id
    this.waitForExit()
    void this.sendLeave()
  }

  /** `room.leave`, пока выход не подтверждён: нет связи — сказать, дальше повторит `onConnected`. */
  private async sendLeave() {
    const id = this.leaving
    if (!id) return
    await liveSend({ type: 'room.leave', room: id }).catch((e) => {
      if (id !== this.leaving) return
      if (id === this.roomId) this.cancelClose()
      toast.show(failText(e))
    })
  }

  /** Сервер может отказать. До подтверждения не останавливаем воспроизведение. */
  private waitForExit() {
    this.closing = true
    const timer = setTimeout(() => {
      this.cancelClose()
      toast.show(roomErrorText('timeout'))
      if (this.roomId === this.leaving) void this.load()
      else void this.sendJoin()
    }, JOIN_TTL_MS)
    this.closeTimer = timer
    return timer
  }

  private requestClose(id: string, client_rev: number) {
    if (this.closing) return
    const timer = this.waitForExit()
    void liveSend({ type: 'room.op', room: id, op: { type: 'close' }, client_rev }).catch((e) => {
      if (this.closeTimer !== timer) return
      this.cancelClose()
      toast.show(failText(e))
    })
  }

  /** Одна точка для кнопки в комнате, плеера, клавиатуры и медиакоманд. */
  command(cmd: RoomCommand) {
    const room = this.room
    if (!room || room.closed || !this.roomId || !this.usable || !room.queue[room.pos]) return
    if (typeof cmd === 'object') {
      if (Number.isFinite(cmd.position_ms)) this.op(cmd)
      return
    }
    if (cmd === 'next' || cmd === 'prev') return this.op({ type: cmd })
    const pause = cmd === 'pause' || (cmd === 'toggle' && room.playing && !this.localPaused)
    if (room.host === this.me) {
      if (pause === room.playing) {
        const duration = this.tracks.get(room.queue[room.pos].ref)?.duration_ms
        const position = Math.min(duration || 86_400_000, anchorPosition(room, this.now()))
        this.op(pause ? { type: 'pause', position_ms: position } : { type: 'play' })
      }
      return
    }
    if (this.localPaused === pause) return
    this.localPaused = pause
    this.playback.follow(room, this.localPaused)
  }

  /** Действие участника: предсказание сразу, отправка — сервер скажет `room.state` или `room.error`. */
  op(op: RoomOp) {
    const cur = this.room
    const id = this.roomId
    if (!cur || !id) return
    if (op.type === 'suggest') return void this.suggest(op.ref)
    if (op.type === 'leave') return this.leave()
    const res = applyOp(cur, this.me, op, this.now(), Number.MAX_SAFE_INTEGER)
    if (!res.ok) {
      if (res.error !== 'noop') toast.show(roomErrorText(res.error))
      return
    }
    if (op.type === 'close') return this.requestClose(id, this.confirmed?.rev ?? cur.rev)
    this.pending = [...this.pending, op]
    this.room = res.room
    this.playback.follow(res.room, this.localPaused)
    this.scheduleAdvance()
    this.cancelRollback()
    this.rollback = setTimeout(() => {
      if (this.pending.some((entry) => entry.type === 'pause') && !this.room?.playing) {
        // Без подтверждения нельзя возобновлять звук из старого снимка.
        toast.show(t('Нет подтверждения паузы. Проверяем состояние комнаты.'))
        void this.load()
      } else this.revert()
    }, PREDICT_TTL_MS)
    liveSend({ type: 'room.op', room: id, op, client_rev: this.confirmed?.rev ?? cur.rev }).catch((e) => {
      if (this.roomId !== id || !this.pending.includes(op)) return
      toast.show(failText(e))
      this.revert()
    })
  }

  private revert() {
    this.cancelRollback()
    this.pending = []
    if (this.confirmed) this.adopt(this.confirmed)
  }

  /** Лидер: трек доиграл по часам сервера — `next`. Таймер ставим на каждое новое состояние и когда пришла длительность. */
  private scheduleAdvance() {
    this.cancelAdvance()
    const room = this.room
    if (!room || room.closed || !room.playing || room.leader !== this.me || room.pos + 1 >= room.queue.length) return
    const duration = this.tracks.get(room.queue[room.pos].ref)?.duration_ms ?? 0
    const key = `${room.id}:${room.rev}:${room.pos}`
    if (!duration || key === this.advancedKey) return
    const now = this.now()
    const wait = Math.max(0, room.anchor.server_ts_ms - now) + Math.max(0, duration - anchorPosition(room, now))
    this.advanceTimer = setTimeout(() => this.advance(key), wait)
  }

  private advance(key: string) {
    this.advanceTimer = null
    const room = this.room
    if (!room || `${room.id}:${room.rev}:${room.pos}` !== key) return
    this.advancedKey = key
    this.op({ type: 'next' })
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
  }

  private nameOf(username: string): string {
    return this.room?.members.find((m) => m.username === username)?.display_name || username
  }

  // ——— треки очереди ———

  /** Карточка трека: кэш, потом сервис. */
  async track(ref: string): Promise<Track | null> {
    const known = this.tracks.get(ref)
    if (known) return known
    const cached = await api.cachedTracks([ref]).catch(() => [] as Track[])
    let found = cached.find((x) => x.ref === ref && x.title)
    if (!found) found = (await api.fillTracks([ref]).catch(() => ({ tracks: [] as Track[] }))).tracks.find((x) => x.ref === ref && x.title)
    if (found) this.remember([found])
    return found ?? null
  }

  private remember(list: Track[]) {
    const next = new Map(this.tracks)
    for (const tr of list) next.set(tr.ref, tr)
    this.tracks = next
    this.scheduleAdvance() // могла прийти длительность играющего трека
  }

  /** Недостающие карточки очереди — пачками: из кэша, остальное у сервиса (плеер ждёт их через `track`). */
  private async fillTracks(refs: string[]) {
    const need = [...new Set(refs)].filter((r) => !this.tracks.has(r) && !this.asking.has(r))
    if (!need.length) return
    need.forEach((r) => this.asking.add(r))
    try {
      for (let i = 0; i < need.length; i += FILL_CHUNK) {
        const chunk = need.slice(i, i + FILL_CHUNK)
        const cached = await api.cachedTracks(chunk).catch(() => [] as Track[])
        const have = cached.filter((x) => x.title)
        this.remember(have)
        const left = chunk.filter((r) => !have.some((x) => x.ref === r))
        if (left.length) this.remember((await api.fillTracks(left).catch(() => ({ tracks: [] as Track[] }))).tracks.filter((x) => x.title))
      }
    } finally {
      need.forEach((r) => this.asking.delete(r))
    }
  }
}

export const roomLive = new RoomLive()
