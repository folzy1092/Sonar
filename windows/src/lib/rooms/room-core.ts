// Комната совместного прослушивания (docs/ROOMS.md): состояние, роли и права, операции с `rev`.
// Чистое ядро без сети: пока комнат на сервере нет, им пользуется демо-экран, потом тем же правилам следует сервер
// (он — источник истины, клиент только принимает снимки с бо́льшим `rev`). iPhone — `Core/Rooms/RoomCore.swift`,
// Android — `core/rooms/RoomCore.kt`, сервер — `server/sonar/rooms.py`: правила менять во всех четырёх местах и в docs/ROOMS.md.

export interface RoomMember {
  username: string
  display_name: string | null
  avatar_url: string | null
  /** Прежний сервер не присылает поля совместного выбора. */
  queue_editor?: boolean
  vote_entry?: string | null
  next_ready?: boolean | null
}

export interface RoomItem {
  ref: string
  added_by: string
  /** Стабилен при перестановках. На прежнем сервере отсутствует. */
  entry_id?: string
}

/** Якорь времени: в момент `server_ts_ms` (часы сервера) лидер был на `position_ms`. */
export interface RoomAnchor {
  server_ts_ms: number
  position_ms: number
}

export interface Room {
  id: string
  /** Создал комнату, единственный может её закрыть. */
  host: string
  /** Кто ведёт очередь и переключает треки. Общая пауза остаётся у хоста. */
  leader: string
  /** Могут менять очередь. Хост и лидер — всегда, без записи здесь. */
  djs: string[]
  members: RoomMember[]
  queue: RoomItem[]
  /** Индекс играющего трека в `queue`. */
  pos: number
  playing: boolean
  /** Общая скорость. Прежний сервер не присылает поле и всегда играет на 1×. */
  speed?: number
  blend?: import('./room-blend').RoomBlend
  anchor: RoomAnchor
  /** Номер версии: растёт на каждую принятую операцию. */
  rev: number
  closed: boolean
}

export type RoomRole = 'host' | 'leader' | 'dj' | 'listener'

export type RoomOp =
  | { type: 'join'; member: RoomMember }
  | { type: 'leave' }
  | { type: 'play'; position_ms?: number }
  | { type: 'pause'; position_ms: number }
  | { type: 'seek'; position_ms: number }
  | { type: 'speed.set'; speed: number }
  | { type: 'next' }
  | { type: 'prev' }
  | { type: 'jump'; index: number }
  | { type: 'queue.add'; ref: string }
  | { type: 'queue.clear' }
  | { type: 'queue.editor.set'; username: string; on: boolean }
  | { type: 'queue.vote'; entry_id: string; on: boolean }
  | { type: 'queue.ready'; entry_id: string; ready: boolean | null }
  | { type: 'queue.remove'; index: number }
  | { type: 'queue.move'; from: number; to: number }
  | { type: 'leader.set'; username: string }
  | { type: 'dj.set'; username: string; on: boolean }
  | { type: 'suggest'; ref: string }
  | { type: 'close' }

export type RoomError = 'closed' | 'forbidden' | 'full' | 'not_member' | 'bad_index' | 'no_user' | 'noop' | 'bad_speed'

export type RoomResult = { ok: true; room: Room } | { ok: false; error: RoomError }

/** Участников бесплатно и с Sonar Deep у хоста (решение владельца 2026-11-25; потом — `GET /config`). */
export const ROOM_MAX_MEMBERS = 4
export const ROOM_QUEUE_MAX = 1000
export const ROOM_MAX_MEMBERS_DEEP = 8

/** Предел комнаты: решает подписка хоста, а не того, кто заходит. */
export const roomLimit = (hostHasDeep: boolean) => (hostHasDeep ? ROOM_MAX_MEMBERS_DEEP : ROOM_MAX_MEMBERS)

const isMember = (room: Room, username: string) => room.members.some((m) => m.username === username)

/** Роли участника, сильнейшая первой. Не участник — пустой список. */
export function rolesOf(room: Room, username: string): RoomRole[] {
  if (!isMember(room, username)) return []
  const roles: RoomRole[] = []
  if (room.host === username) roles.push('host')
  if (room.leader === username) roles.push('leader')
  if (room.djs.includes(username)) roles.push('dj')
  return roles.length ? roles : ['listener']
}

/** Главная роль — для подписи в списке участников. */
export function mainRole(room: Room, username: string): RoomRole | null {
  return rolesOf(room, username)[0] ?? null
}

/** Переключает треки и перематывает: хост и назначенный им ведущий. */
export function canControl(room: Room, username: string): boolean {
  return isMember(room, username) && (room.host === username || room.leader === username)
}

export function supportsRoomChoices(room: Room): boolean {
  return room.members.length > 0 && room.members.every(m => typeof m.queue_editor === 'boolean')
}

/** Гостю можно выдать правку очереди без общей скорости и пульта. */
export function canEditQueue(room: Room, username: string): boolean {
  return room.members.some(m => m.username === username &&
    (m.queue_editor === true || room.host === username || room.leader === username || room.djs.includes(username)))
}

/** Только хост назначает ведущего и диджеев. */
export function canManageRoles(room: Room, username: string): boolean {
  return isMember(room, username) && room.host === username
}

export function validSpeed(speed: unknown): speed is number {
  return typeof speed === 'number' && speed >= 0.5 && speed <= 2 && Math.round(speed * 100) / 100 === speed
}

export const roomSpeed = (room: Pick<Room, 'speed'>) => validSpeed(room.speed) ? room.speed : 1

/** Права операции; target сужает единственное исключение для возврата пульта. */
export function can(room: Room, username: string, op: RoomOp['type'], target?: string): boolean {
  if (op === 'join') return !room.closed
  if (!isMember(room, username)) return false
  switch (op) {
    case 'leave':
    case 'suggest':
      return true
    case 'play':
    case 'pause':
      return room.host === username
    case 'speed.set':
      return validSpeed(room.speed) && (room.host === username || room.djs.includes(username))
    case 'seek':
    case 'next':
    case 'prev':
    case 'jump':
      return canControl(room, username)
    case 'queue.add':
    case 'queue.remove':
    case 'queue.move':
      return canEditQueue(room, username)
    case 'queue.vote':
    case 'queue.ready':
      return supportsRoomChoices(room)
    case 'queue.editor.set':
      return supportsRoomChoices(room) && canManageRoles(room, username)
    case 'leader.set':
      return canManageRoles(room, username) || (room.leader === username && username !== room.host
        && target === room.host && isMember(room, room.host))
    case 'dj.set':
      return canManageRoles(room, username)
    case 'queue.clear':
    case 'close':
      return room.host === username
  }
}

/** Позиция лидера сейчас по якорю (часы сервера). */
export function anchorPosition(room: Pick<Room, 'anchor' | 'playing' | 'speed'>, serverNow: number): number {
  const { server_ts_ms, position_ms } = room.anchor
  const elapsed = Math.max(0, serverNow - server_ts_ms)
  return room.playing ? position_ms + Math.round(elapsed * Math.round(roomSpeed(room) * 100) / 100) : position_ms
}

function reanchor(room: Room, now: number): RoomAnchor {
  return {
    server_ts_ms: room.playing ? Math.max(now, room.anchor.server_ts_ms) : now,
    position_ms: anchorPosition(room, now),
  }
}

/** Через сколько после команды стартует новый трек: у каждого успевает прогреться поток. */
export const START_DELAY_MS = 1500

const fail = (error: RoomError): RoomResult => ({ ok: false, error })

/**
 * Применить операцию участника `by` в момент `serverNow`. Не меняет исходную комнату.
 * Всё, что прошло, увеличивает `rev` на 1; отказ — `rev` прежний.
 * `suggest` состояние не меняет (предложение уходит лидеру и диджеям отдельным сообщением) — `noop`.
 */
export function applyOp(room: Room, by: string, op: RoomOp, serverNow: number, maxMembers = ROOM_MAX_MEMBERS): RoomResult {
  if (room.closed) return fail('closed')
  if (op.type === 'join') {
    if (op.member.username !== by) return fail('forbidden')
    if (isMember(room, by)) return fail('noop')
    if (room.members.length >= maxMembers) return fail('full')
    return done(room, { members: [...room.members, freshMember(op.member)] })
  }
  if (!isMember(room, by)) return fail('not_member')
  if (!can(room, by, op.type, op.type === 'leader.set' ? op.username : undefined)) return fail('forbidden')

  const at = (position_ms: number, playing = room.playing) => ({ anchor: { server_ts_ms: serverNow, position_ms: Math.max(0, position_ms) }, playing })
  /** Новый трек: начинается у всех через START_DELAY_MS, якорь — в будущем на нуле. */
  const startTrack = (pos: number) => ({ pos, anchor: { server_ts_ms: serverNow + START_DELAY_MS, position_ms: 0 } })

  switch (op.type) {
    case 'leave':
      return leave(room, by, serverNow)
    case 'play':
      if (room.playing) return fail('noop')
      return done(room, at(op.position_ms ?? anchorPosition(room, serverNow), true))
    case 'pause':
      if (!room.playing) return fail('noop')
      return done(room, at(anchorPosition(room, serverNow), false))
    case 'speed.set':
      if (!validSpeed(op.speed)) return fail('bad_speed')
      if (op.speed === room.speed) return fail('noop')
      return done(room, { speed: op.speed, anchor: reanchor(room, serverNow) })
    case 'seek':
      return done(room, at(op.position_ms))
    case 'next':
      if (room.pos + 1 >= room.queue.length) return fail('bad_index')
      return done(room, startTrack(room.pos + 1))
    case 'prev':
      // как у плеера: дальше 3 с — в начало трека, иначе — предыдущий
      if (anchorPosition(room, serverNow) > 3000 || room.pos === 0) return done(room, at(0))
      return done(room, startTrack(room.pos - 1))
    case 'jump':
      if (!inRange(room.queue, op.index)) return fail('bad_index')
      return done(room, startTrack(op.index))
    case 'queue.add':
      if (room.queue.length >= ROOM_QUEUE_MAX) return fail('full')
      return done(room, { queue: [...room.queue, { ref: op.ref, added_by: by, entry_id: 'r' + (room.rev + 1) }] })
    case 'queue.clear':
      if (!room.queue.length && !room.playing) return fail('noop')
      return done(room, { queue: [], pos: 0, ...at(0, false) })
    case 'queue.remove': {
      if (!inRange(room.queue, op.index) || op.index === room.pos) return fail('bad_index')
      const queue = room.queue.filter((_, i) => i !== op.index)
      return done(room, { queue, pos: op.index < room.pos ? room.pos - 1 : room.pos })
    }
    case 'queue.move': {
      if (!inRange(room.queue, op.from) || !inRange(room.queue, op.to)) return fail('bad_index')
      if (op.from === op.to) return fail('noop')
      const queue = [...room.queue]
      const [item] = queue.splice(op.from, 1)
      queue.splice(op.to, 0, item)
      return done(room, { queue, pos: movedPos(room.pos, op.from, op.to) })
    }
    case 'queue.editor.set':
    case 'queue.vote':
    case 'queue.ready': {
      const target = op.type === 'queue.editor.set' ? op.username : by
      const member = room.members.find(m => m.username === target)
      if (!member) return fail('no_user')
      const update = (patch: Partial<RoomMember>) =>
        done(room, { members: room.members.map(m => m.username === target ? { ...m, ...patch } : m) })
      if (op.type === 'queue.editor.set') {
        if (target === room.host) return fail('forbidden')
        if (op.on === member.queue_editor) return fail('noop')
        return update({ queue_editor: op.on })
      }
      if (op.type === 'queue.ready') {
        if (room.queue[room.pos + 1]?.entry_id !== op.entry_id) return fail('bad_index')
        if (op.ready === (member.next_ready ?? null)) return fail('noop')
        return update({ next_ready: op.ready })
      }
      if (!room.queue.some((item, i) => i > room.pos && item.entry_id === op.entry_id)) return fail('bad_index')
      if (op.on === (member.vote_entry === op.entry_id)) return fail('noop')
      return update({ vote_entry: op.on ? op.entry_id : null })
    }
    case 'leader.set':
      if (!isMember(room, op.username)) return fail('no_user')
      if (room.leader === op.username) return fail('noop')
      // новый лидер подхватывает с той же точки — у слушателей ничего не дёргается
      return done(room, { leader: op.username, anchor: reanchor(room, serverNow) })
    case 'dj.set': {
      if (!isMember(room, op.username)) return fail('no_user')
      const has = room.djs.includes(op.username)
      if (has === op.on) return fail('noop')
      return done(room, { djs: op.on ? [...room.djs, op.username] : room.djs.filter((u) => u !== op.username) })
    }
    case 'suggest':
      return fail('noop')
    case 'close':
      return done(room, { closed: true, playing: false })
  }
}

function leave(room: Room, by: string, serverNow: number): RoomResult {
  // ушёл хост — комната закрывается (как «Закрыть»): чужую комнату без хозяина никто не закроет
  if (room.host === by) return done(room, { closed: true, playing: false, members: room.members.filter((m) => m.username !== by) })
  const members = room.members.filter((m) => m.username !== by)
  const djs = room.djs.filter((u) => u !== by)
  if (room.leader !== by) return done(room, { members, djs })
  // ушёл лидер — пульт возвращается хосту с той же точки
  return done(room, {
    members,
    djs,
    leader: room.host,
    anchor: reanchor(room, serverNow),
  })
}

const inRange = (list: unknown[], i: number) => Number.isInteger(i) && i >= 0 && i < list.length

/** Куда уезжает играющий трек после перестановки `from → to`. */
export function movedPos(pos: number, from: number, to: number): number {
  if (from === pos) return to
  if (from < pos && to >= pos) return pos - 1
  if (from > pos && to <= pos) return pos + 1
  return pos
}

function freshMember(member: RoomMember): RoomMember {
  return { ...member, queue_editor: false, vote_entry: null, next_ready: null }
}

function done(room: Room, patch: Partial<Room>): RoomResult {
  const next = { ...room, ...patch, rev: room.rev + 1 }
  if (supportsRoomChoices(room)) {
    if (next.closed) next.members = next.members.map(freshMember)
    else if (patch.queue || patch.pos !== undefined) {
      const future = new Set(next.queue.slice(next.pos + 1).map(item => item.entry_id))
      const sameNext = room.queue[room.pos + 1]?.entry_id === next.queue[next.pos + 1]?.entry_id
      next.members = next.members.map(m => ({
        ...m,
        vote_entry: m.vote_entry && future.has(m.vote_entry) ? m.vote_entry : null,
        next_ready: sameNext ? m.next_ready : null,
      }))
    }
  }
  return { ok: true, room: next }
}

/** Принять снимок с сервера: только новее нашего. Старый или повтор — оставляем свой. */
export function acceptSnapshot(local: Room | null, incoming: Room): Room {
  if (!local || local.id !== incoming.id || incoming.rev > local.rev) return incoming
  return local
}

/** Пустая комната хоста: он же лидер и единственный участник. */
export function newRoom(id: string, host: RoomMember, queue: string[], serverNow: number): Room {
  return {
    id,
    host: host.username,
    leader: host.username,
    djs: [],
    members: [freshMember(host)],
    queue: queue.map((ref, i) => ({ ref, added_by: host.username, entry_id: 'q' + i })),
    pos: 0,
    // комната открывается на паузе: хост сам решает, когда начать
    playing: false,
    speed: 1,
    anchor: { server_ts_ms: serverNow, position_ms: 0 },
    rev: 1,
    closed: false,
  }
}
