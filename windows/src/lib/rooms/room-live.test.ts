import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { privateSession } from '../private-session.svelte'
import { confirm } from '../confirm.svelte'

const h = vi.hoisted(() => ({
  handlers: {} as Record<string, (e: { payload: unknown }) => void>,
  invoke: vi.fn(),
  toast: vi.fn(),
  go: vi.fn(),
  finishRoom: vi.fn(),
  follow: vi.fn(),
  intent: 0,
  stop: vi.fn(),
  resyncNow: vi.fn(),
  /** Карточки треков, которые «знает» кэш (ref → длительность). */
  cards: {} as Record<string, number>,
  scope: { loaded: true, stamp: 'scope-a', visibility: 'friends' },
  session: { signedIn: true, checked: true, reachable: true, sessionGeneration: 0, user: { username: 'me' } },
  offline: { on: false },
}))

vi.mock('@tauri-apps/api/event', () => ({
  listen: async (name: string, cb: (e: { payload: unknown }) => void) => {
    h.handlers[name] = cb
    return () => {}
  },
}))
vi.mock('@tauri-apps/api/core', () => ({ invoke: (...a: unknown[]) => h.invoke(...a) }))
vi.mock('../tauri', () => ({ isTauri: true }))
vi.mock('../account.svelte', () => ({ account: h.session }))
vi.mock('../settings.svelte', () => ({ settings: {
  get loaded() { return h.scope.loaded }, loadFailed: false, get: () => h.scope.visibility, verifiedProfileStamp: () => h.scope.stamp,
} }))
vi.mock('../offline.svelte', () => ({ offline: h.offline }))
vi.mock('../toast.svelte', () => ({ toast: { show: (...a: unknown[]) => h.toast(...a), dismissPeer: vi.fn() } }))
vi.mock('../i18n.svelte', () => ({ t: (s: string, p?: Record<string, string>) => (p ? s.replace(/\{(\w+)\}/g, (_, k) => p[k]) : s) }))
vi.mock('../api', () => ({
  api: {
    cachedTracks: async (refs: string[]) => refs.filter((r) => r in h.cards).map((ref) => ({ ref, title: ref, artist: 'a', duration_ms: Math.abs(h.cards[ref]), available: h.cards[ref] > 0 })),
    fillTracks: async () => ({ tracks: [], failed: [] }),
  },
}))
vi.mock('../../app/router.svelte', () => ({ router: { finishRoom: h.finishRoom, go: (...a: unknown[]) => h.go(...a) } }))
vi.mock('./room-playback.svelte', () => ({
  RoomPlayback: class {
    get intentVersion() { return h.intent }
    personalBatch() { return { refs: ['sc:9','sc:9'], skipped: 1, tooLong: false } }
    follow = h.follow
    stop = h.stop
    resyncNow = h.resyncNow
  },
}))

import { failText, JOIN_TTL_MS, POLL_MS, PREDICT_TTL_MS, roomCapacity, roomErrorText, roomLive } from './room-live.svelte'
import type { Room } from './room-core'
import { roomSelection } from './room-selection.svelte'
import { prepareSeed } from './room-seed'

const room = (over: Partial<Room> = {}): Room => ({
  id: 'r1',
  host: 'me',
  leader: 'me',
  djs: [],
  members: [{ username: 'me', display_name: 'Я', avatar_url: null }],
  queue: [
    { ref: 'sc:1', added_by: 'me' },
    { ref: 'sc:2', added_by: 'me' },
  ],
  pos: 0,
  playing: false,
  anchor: { server_ts_ms: 1000, position_ms: 0 },
  rev: 1,
  closed: false,
  ...over,
})

const live = (payload: Record<string, unknown>) => h.handlers['live-event']({ payload })
/** Сообщения, которые ушли по сокету (`live_send`). */
const sent = () => h.invoke.mock.calls.filter((c) => c[0] === 'live_send').map((c) => (c[1] as { msg: Record<string, unknown> }).msg)
const flush = () => new Promise((r) => setTimeout(r, 0))

beforeEach(async () => {
  h.invoke.mockReset().mockImplementation(async (cmd: string, args: { path?: string }) => {
    if (cmd === 'room_api' && args.path === 'config') return { room_limit: { free: 5, deep: 9 } }
    if (cmd === 'room_api') return { rooms: [], invites: [] }
    return undefined
  })
  h.toast.mockReset()
  h.go.mockReset()
  h.finishRoom.mockReset()
  privateSession.set(false)
  h.scope = { loaded: true, stamp: 'scope-a', visibility: 'friends' }
  h.session.checked = h.session.reachable = true
  h.intent = 0
  h.follow.mockReset()
  h.stop.mockReset()
  h.resyncNow.mockReset()
  h.cards = {}
  h.session.signedIn = true
  h.offline.on = false
  await roomLive.listenGlobal()
  roomLive.leave()
  // выход из прошлого теста считаем подтверждённым — каждый тест начинает с чистого листа
  for (const id of ['r1', 'new', 'mine']) live({ type: 'room.state', room: room({ id, members: [], closed: true }) })
  for (const i of [...roomLive.invites]) roomLive.decline(i.room_id)
  h.invoke.mockClear()
})

afterEach(() => {
  vi.useRealTimers()
  roomLive.leave()
})

describe('вход в комнату', () => {
  it('room.join уходит по сокету, room.state с сервера становится комнатой и ведёт плеер', async () => {
    await roomLive.accept('r1')
    expect(sent()).toEqual([{ type: 'room.join', transport_version: 2, room: 'r1' }])
    expect(roomLive.room).toBeNull()

    live({ type: 'room.state', room: room() })

    expect(roomLive.room?.id).toBe('r1')
    expect(h.follow).toHaveBeenCalledWith(expect.objectContaining({ id: 'r1' }), 0)
  })

  it('чужие комнаты и мусор вместо снимка игнорируются', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room({ id: 'other' }) })
    live({ type: 'room.state', room: { id: 'r1' } })
    expect(roomLive.room).toBeNull()
  })

  it('отказ при входе (нет мест) — комнаты нет, человеку понятный текст', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.error', room: 'r1', code: 'full' })
    expect(roomLive.room).toBeNull()
    expect(h.toast).toHaveBeenCalledWith('В комнате нет мест')
  })

  it('моя открытая комната находится при загрузке и подписывается по сокету', async () => {
    h.invoke.mockImplementation(async (cmd: string, args: { path?: string }) => {
      if (cmd === 'room_api') return { rooms: [room({ id: 'mine' })], invites: [{ room_id: 'r9', from: 'mira' }] }
      return undefined
    })
    await roomLive.load()
    expect(roomLive.room?.id).toBe('mine')
    expect(roomLive.invites).toEqual([{ room_id: 'r9', from: 'mira' }])
    expect(roomLive.limit).toEqual({ free: 5, deep: 9 }) // из GET /config
    expect(sent()).toContainEqual({ type: 'room.join', transport_version: 2, room: 'mine' })
  })

  it('создание: POST /rooms с приглашёнными, потом подписка на комнату', async () => {
    h.invoke.mockImplementation(async (cmd: string, args: { method?: string; path?: string; body?: unknown }) => {
      if (cmd === 'room_api' && args.method === 'POST') return room({ id: 'new' })
      return undefined
    })
    expect(await roomLive.create(['mira'])).toBe(true)
    expect(h.invoke).toHaveBeenCalledWith('room_api', { method: 'POST', path: 'rooms', body: { invite: ['mira'] } })
    expect(roomLive.room?.id).toBe('new')
    expect(sent()).toContainEqual({ type: 'room.join', transport_version: 2, room: 'new' })
  })

  it('создание: у хоста уже есть комната — тост без кодов', async () => {
    h.invoke.mockRejectedValue('room:already_open')
    expect(await roomLive.create()).toBe(false)
    expect(h.toast).toHaveBeenCalledWith('У тебя уже есть открытая комната — закрой её или выйди')
    expect(roomLive.room).toBeNull()
  })
})

describe('приглашение из личного чата', () => {
  const first = { ref: 'sc:722', title: 'A', artist: 'B', artists: [], duration_ms: 123000, cover_url: null,
    album: null, url: null, explicit: false, available: true }
  const empty = room({ id: 'new', queue: [] })
  const seed = prepareSeed({ tracks: [first], order: [0], entryIds: [1], pos: 0, positionMs: 31000, playing: false, context: 'favorites' })

  it('одна карточка после атомарной публикации. Повтор room.join не добавляет трек второй раз', async () => {
    const created = { ...empty, queue: [{ ref: first.ref, entry_id: 'q0', added_by: 'me' }], anchor: { server_ts_ms: 1000, position_ms: 31000 } }
    h.invoke.mockResolvedValueOnce({ part: 0, total: 1 }).mockResolvedValueOnce(created)
    const send = vi.fn()
    const invite = () => roomLive.inviteFromChat('d1', 'mira', 'Мира', seed, send)
    const result = invite()
    expect(await invite()).toBe(false)
    expect(await result).toBe(true)
    expect(await invite()).toBe(false)
    expect(h.invoke.mock.calls.filter(([cmd]) => cmd === 'room_api')).toEqual([
      ['room_api', { method: 'POST', path: 'rooms/queue/part', body: {
        request_id: seed.requestId, total: 1, part: 0, refs: [first.ref],
      } }],
      ['room_api', { method: 'POST', path: 'rooms/queue/create', body: {
        request_id: seed.requestId, total: 1, pos: 0, position_ms: 31000, playing: false, invite: ['mira'],
      } }],
    ])
    expect(roomLive.invited).toEqual(['mira'])
    expect(send).toHaveBeenCalledTimes(1)
    expect(send).toHaveBeenCalledWith(expect.objectContaining({
      thread_id: 'd1', from: 'me', text: '', reply_to: null,
      attachments: [{ kind: 'room', room_id: 'new', host: 'me', title: 'Комната · Я' }],
    }))
    expect(sent()).toEqual([{ type: 'room.join', transport_version: 2, room: 'new' }])
    live({ type: 'room.state', room: created })
    live({ type: 'room.state', room: created })
    expect(sent().slice(1)).toEqual([])
    expect(roomLive.room?.queue).toEqual(created.queue)
    expect(roomLive.room?.anchor.position_ms).toBe(31000)
    expect(roomLive.room?.playing).toBe(false)
  })

  it.each([{ ...first, ref: 'local:1234' }, { ...first, ref: 'sc:' + 'a'.repeat(198) }, { ...first, available: false }, null])(
    'не добавляет локальный, недоступный или отсутствующий трек', async (track) => {
      const invalid = prepareSeed({ tracks: track ? [track] : [], order: [0], entryIds: [1], pos: 0, positionMs: 0, playing: false, context: null })
      expect(await roomLive.create(['mira'], invalid)).toBe(false)
      expect(sent()).toEqual([])
      expect(h.invoke).not.toHaveBeenCalled()
    },
  )

  it('существующая комната сохраняет очередь. При отказе и sent=false карточка не отправляется', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    h.invoke.mockClear().mockRejectedValueOnce('room:not_allowed').mockResolvedValueOnce({ sent: false }).mockResolvedValueOnce({ sent: true })
    const send = vi.fn().mockResolvedValue(false)
    const invite = () => roomLive.inviteFromChat('d2', 'mira', 'Мира', seed, send)
    expect(await invite()).toBe(false)
    expect(await invite()).toBe(false)
    expect(send).not.toHaveBeenCalled()
    const pending = invite()
    expect(roomLive.inviting).toEqual(['mira'])
    expect(await invite()).toBe(false)
    expect(await pending).toBe(true) // ЛС не доставлено, серверное приглашение остаётся
    expect(roomLive.inviting).toEqual([])
    expect(roomLive.invited).toEqual(['mira'])
    expect(send).toHaveBeenCalledTimes(1)
    expect(h.invoke).toHaveBeenCalledTimes(3)
    expect(roomLive.room?.queue).toEqual(room().queue)
    live({ type: 'room.state', room: room({ rev: 2, members: [...room().members, { ...room().members[0], username: 'mira' }] }) })
    expect(roomLive.invited).toEqual([])
  })

  it('смена аккаунта или офлайн во время POST отменяет продолжение операции', async () => {
    const send = vi.fn()
    for (const state of ['other', 'offline']) {
      h.invoke.mockResolvedValueOnce({ part: 0, total: 1 })
      const result = roomLive.inviteFromChat('d3', 'mira', 'Мира', seed, send)
      if (state === 'other') h.session.user.username = 'other'
      else {
        h.offline.on = true
        roomLive.syncUsable()
        h.offline.on = false
      }
      expect(await result).toBe(false)
      h.session.user.username = 'me'
    }
    expect(send).not.toHaveBeenCalled()
    expect(roomLive.room).toBeNull()
    expect(sent()).toEqual([])
  })

  it('вход только по серверному приглашению от собеседника, без выхода из другой комнаты', () => {
    live({ type: 'room.invite', room_id: 'r1', from: 'mira' })
    expect(roomLive.openFromChat('r1', 'other')).toBe(false)
    expect(roomLive.openFromChat('r2', 'mira')).toBe(false)
    expect(roomLive.openFromChat('r1', 'mira')).toBe(true)
    expect(roomLive.openFromChat('r1', 'mira')).toBe(false)
    live({ type: 'room.state', room: room({ host: 'mira', members: [...room().members, mira] }) })
    live({ type: 'room.invite', room_id: 'r2', from: 'other' })
    expect(roomLive.openFromChat('r2', 'other')).toBe(false)
    expect(roomLive.openFromChat('r1', 'mira')).toBe(true)
    expect(sent()).toEqual([{ type: 'room.join', transport_version: 2, room: 'r1' }])
  })
})

describe('операции: предсказание и откат', () => {
  beforeEach(async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    h.invoke.mockClear()
  })

  it('неполный состав участников и старое закрытие не прерывают сеанс', () => {
    live({ type: 'room.state', room: room({ rev: 2, members: [] }) })
    live({ type: 'room.state', room: room({ rev: 2, members: [mira] }) })
    live({ type: 'room.state', room: { ...room({ rev: 2 }), members: [null] } })
    live({ type: 'room.state', room: { ...room({ rev: 2 }), members: [{}] } })
    live({ type: 'room.state', room: room({ rev: 1, closed: true }) })
    expect(roomLive.room?.rev).toBe(1)
    expect(h.finishRoom).not.toHaveBeenCalled()
  })

  it('при тайм-ауте закрытия сверяем комнату и разрешаем повтор', async () => {
    vi.useFakeTimers()
    roomLive.op({ type: 'close' })
    await vi.advanceTimersByTimeAsync(PREDICT_TTL_MS)
    expect(roomLive.room?.id).toBe('r1')
    expect(sent().at(-1)).toMatchObject({ type: 'room.join', room: 'r1' })
    roomLive.op({ type: 'close' })
    expect(sent().filter(m => m.type === 'room.op')).toHaveLength(2)
    expect(h.finishRoom).not.toHaveBeenCalled()
  })

  it('до подтверждения закрытия остаёмся в комнате, отказ допускает повтор', () => {
    roomLive.op({ type: 'close' })
    roomLive.op({ type: 'close' })
    expect(roomLive.room?.closed).toBe(false)
    expect(sent()).toHaveLength(1)
    live({ type: 'room.error', room: 'r1', code: 'forbidden' })
    expect(roomLive.room?.closed).toBe(false)
    expect(h.finishRoom).not.toHaveBeenCalled()
    roomLive.op({ type: 'close' })
    expect(sent()).toHaveLength(2)
    live({ type: 'room.state', room: room({ closed: true, rev: 2 }) })
    expect(h.finishRoom).toHaveBeenCalledTimes(1)
    expect(roomLive.room).toBeNull()
  })

  it('запоздавший REST не возвращает уже закрытую комнату', async () => {
    let reply!: (value: unknown) => void
    h.invoke.mockImplementationOnce(() => new Promise(resolve => { reply = resolve }))
    const load = roomLive.load()
    live({ type: 'room.state', room: room({ closed: true, rev: 2 }) })
    reply({ rooms: [room()], invites: [] })
    await load
    expect(roomLive.room).toBeNull()
    expect(h.toast).toHaveBeenCalledWith('Комната закрыта')
  })

  it('своё действие видно сразу, на сервер уходит с client_rev', () => {
    roomLive.op({ type: 'seek', position_ms: 5000 })
    expect(roomLive.room?.anchor.position_ms).toBe(5000)
    expect(roomLive.room?.rev).toBe(2)
    expect(sent()).toEqual([{ type: 'room.op', room: 'r1', op: { type: 'seek', position_ms: 5000 }, client_rev: 1 }])
  })

  it('room.state с тем же rev, что предсказали, принимается и заменяет предсказание', () => {
    roomLive.op({ type: 'seek', position_ms: 5000 })
    live({ type: 'room.state', room: room({ rev: 2, anchor: { server_ts_ms: 2000, position_ms: 5000 } }) })
    expect(roomLive.room?.anchor.server_ts_ms).toBe(2000)
    live({ type: 'room.state', room: room({ rev: 1 }) }) // старый снимок не откатывает
    expect(roomLive.room?.rev).toBe(2)
  })

  it('room.error откатывает на снимок сервера и говорит почему', () => {
    roomLive.op({ type: 'seek', position_ms: 5000 })
    live({ type: 'room.error', room: 'r1', code: 'forbidden' })
    expect(roomLive.room?.anchor.position_ms).toBe(0)
    expect(roomLive.room?.rev).toBe(1)
    expect(h.toast).toHaveBeenCalledWith('У этой роли нет на это прав')
  })

  it('сервер промолчал — через PREDICT_TTL_MS возвращаем снимок сервера', () => {
    vi.useFakeTimers()
    roomLive.op({ type: 'seek', position_ms: 7000 })
    expect(roomLive.room?.rev).toBe(2)
    vi.advanceTimersByTime(PREDICT_TTL_MS + 1)
    expect(roomLive.room?.rev).toBe(1)
  })

  it('нет живой связи — действие откатывается, текст понятный', async () => {
    h.invoke.mockRejectedValue('no_live')
    roomLive.op({ type: 'seek', position_ms: 5000 })
    await flush()
    expect(roomLive.room?.rev).toBe(1)
    expect(h.toast).toHaveBeenCalledWith('Нет связи с сервером — комната подключится, когда она появится')
  })

  it('перемотка обычного слушателя на сервер не уходит', () => {
    live({ type: 'room.state', room: room({ rev: 2, host: 'mira', leader: 'mira', members: [...room().members, { username: 'mira', display_name: null, avatar_url: null }] }) })
    h.invoke.mockClear()
    roomLive.op({ type: 'seek', position_ms: 1 })
    expect(sent()).toEqual([])
    expect(h.toast).toHaveBeenCalledWith('У этой роли нет на это прав')
  })

  it('предложение трека — отдельное сообщение, состояние не трогает', async () => {
    roomLive.op({ type: 'suggest', ref: 'sc:9' })
    await flush()
    expect(sent()).toEqual([{ type: 'room.suggest', room: 'r1', ref: 'sc:9' }])
    expect(roomLive.room?.rev).toBe(1)
  })

  it('после подтверждения закрытия возвращаемся из комнаты, снимаем подписку и останавливаем плеер', () => {
    live({ type: 'room.state', room: room({ rev: 2, closed: true }) })
    expect(roomLive.room).toBeNull()
    expect(h.finishRoom).toHaveBeenCalledTimes(1)
    expect(h.stop).toHaveBeenCalled()
    h.invoke.mockClear()
    roomLive.op({ type: 'play' })
    expect(sent()).toEqual([])
  })
})

describe('«Синхронизировать»', () => {
  it('уходит в плеер, только пока мы в комнате', async () => {
    roomLive.resyncNow()
    expect(h.resyncNow).not.toHaveBeenCalled() // комнаты ещё нет
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    roomLive.resyncNow()
    expect(h.resyncNow).toHaveBeenCalledTimes(1)
    live({ type: 'room.error', room: 'r1', code: 'not_member' }) // убрали из комнаты
    roomLive.resyncNow()
    expect(h.resyncNow).toHaveBeenCalledTimes(1)
  })

  it('комната закрыта — плеер уже отпущен, просьба не уходит', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    live({ type: 'room.state', room: room({ rev: 2, closed: true }) })
    roomLive.resyncNow()
    expect(h.resyncNow).not.toHaveBeenCalled()
  })
})

describe('переподключение, часы, приглашения', () => {
  it('связь вернулась — room.join заново и пинги для часов', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    h.invoke.mockClear()
    h.handlers['live-state']({ payload: true })
    await flush()
    expect(sent()).toContainEqual({ type: 'room.join', transport_version: 2, room: 'r1' })
    expect(sent().some((m) => m.type === 'ping')).toBe(true)
  })

  it('связь пропала (false) — ничего не шлём', async () => {
    await roomLive.accept('r1')
    h.invoke.mockClear()
    h.handlers['live-state']({ payload: false })
    await flush()
    expect(sent()).toEqual([])
  })

  it('pong даёт смещение часов сервера', () => {
    const now = Date.now()
    live({ type: 'pong', t0: now - 100, server_ts: now + 5000 })
    expect(roomLive.clock?.offset_ms).toBeGreaterThan(4900)
    expect(roomLive.now()).toBeGreaterThan(now + 4900)
  })

  it('room.invite: карточка + тост «Войти», который заходит в комнату и открывает «Сообщество»', async () => {
    live({ type: 'room.invite', room_id: 'r7', from: 'mira' })
    expect(roomLive.invites).toEqual([{ room_id: 'r7', from: 'mira' }])
    const [text, , action] = h.toast.mock.calls[0]
    expect(text).toBe('mira зовёт тебя в комнату')
    h.invoke.mockClear()
    action.run()
    await flush()
    expect(h.go).toHaveBeenCalledWith('social')
    expect(sent()).toEqual([{ type: 'room.join', transport_version: 2, room: 'r7' }])
    expect(roomLive.invites).toEqual([])
  })

  it('R06 снимает приглашение третьего участника и не принимает предыдущий ответ на вход', async () => {
    live({ type: 'room.invite', room_id: 'r7', from: 'third' })
    const oldAction = h.toast.mock.calls[0][2]
    await roomLive.accept('r1')
    h.invoke.mockClear()
    h.invoke.mockRejectedValueOnce(new Error('offline'))
    roomLive.refreshContact('mira')
    expect(roomLive.hasChatInvite('r7', 'third')).toBe(false)
    live({ type: 'room.state', room: room({ id: 'r1' }) })
    live({ type: 'room.invite', room_id: 'r7', from: 'third' })
    oldAction.run()
    await flush()
    expect(roomLive.room).toBeNull()
    expect(sent()).toEqual([])
    expect(h.go).not.toHaveBeenCalled()
  })

  it('R06 снимает отложенное приглашение и действие в старом уведомлении при сбое обновления', async () => {
    live({ type: 'room.invite', room_id: 'r7', from: 'mira' })
    const action = h.toast.mock.calls[0][2]
    roomLive.decline('r7')
    h.invoke.mockClear()
    h.invoke.mockRejectedValueOnce(new Error('offline'))
    roomLive.refreshContact('mira')
    action.run()
    await flush()
    expect(roomLive.hasChatInvite('r7', 'mira')).toBe(false)
    expect(roomLive.openFromChat('r7', 'mira')).toBe(false)
    expect(sent()).toEqual([])
    expect(h.go).not.toHaveBeenCalled()
  })

  it('«Не сейчас» убирает карточку и не возвращает её при следующей загрузке', async () => {
    live({ type: 'room.invite', room_id: 'r7', from: 'mira' })
    roomLive.decline('r7')
    h.invoke.mockImplementation(async () => ({ rooms: [], invites: [{ room_id: 'r7', from: 'mira' }] }))
    await roomLive.load()
    expect(roomLive.invites).toEqual([])
    expect(roomLive.hasChatInvite('r7', 'mira')).toBe(true)
    expect(roomLive.openFromChat('r7', 'other')).toBe(false)
    expect(roomLive.openFromChat('r7', 'mira')).toBe(true)
    expect(sent()).toEqual([{ type: 'room.join', transport_version: 2, room: 'r7' }])
    expect(roomLive.hasChatInvite('r7', 'mira')).toBe(false)
  })

  it('истёкшее или относящееся к прошлому аккаунту приглашение исчезает и из ЛС', async () => {
    const later = () => {
      live({ type: 'room.invite', room_id: 'old', from: 'mira' })
      roomLive.decline('old')
      expect(roomLive.hasChatInvite('old', 'mira')).toBe(true)
    }
    later()
    await roomLive.load()
    expect(roomLive.openFromChat('old', 'mira')).toBe(false)
    later()
    h.session.signedIn = false
    roomLive.syncUsable()
    h.session.signedIn = true
    expect(roomLive.openFromChat('old', 'mira')).toBe(false)
    expect(sent()).toEqual([])
  })

  it('запоздалый GET не затирает приглашение из сокета и не возвращает принятое', async () => {
    const old = roomLive.load()
    live({ type: 'room.invite', room_id: 'r1', from: 'mira' })
    await old
    expect(roomLive.invites).toEqual([{ room_id: 'r1', from: 'mira' }])
    h.invoke.mockResolvedValueOnce({ rooms: [], invites: [{ room_id: 'r1', from: 'mira' }] })
    const beforeJoin = roomLive.load()
    expect(roomLive.openFromChat('r1', 'mira')).toBe(true)
    await beforeJoin
    expect(roomLive.invites).toEqual([])
    expect(roomLive.hasChatInvite('r1', 'mira')).toBe(false)
  })

  it('в чужую комнату, пока я хост своей, не уходим', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    h.invoke.mockClear()
    await roomLive.accept('r2')
    expect(sent()).toEqual([])
    expect(h.toast).toHaveBeenCalledWith('Сначала закрой свою комнату')
  })

  it('room.suggested попадает в список предложений, повтор не задваивается', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    live({ type: 'room.suggested', room: 'r1', by: 'mira', ref: 'sc:5' })
    live({ type: 'room.suggested', room: 'r1', by: 'mira', ref: 'sc:5' })
    expect(roomLive.suggestions).toEqual([{ by: 'mira', ref: 'sc:5' }])
    roomLive.resolveSuggestion(roomLive.suggestions[0], true)
    expect(roomLive.suggestions).toEqual([])
    expect(sent().at(-1)).toMatchObject({ type: 'room.op', op: { type: 'queue.add', ref: 'sc:5' } })
  })

  it('приглашение друга: sent и «уже в комнате» — разные тосты', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    h.invoke.mockImplementation(async () => ({ username: 'mira', sent: true }))
    await roomLive.invite('mira', 'Мира')
    expect(h.invoke).toHaveBeenCalledWith('room_api', { method: 'POST', path: 'rooms/r1/invite', body: { username: 'mira' } })
    expect(h.toast).toHaveBeenLastCalledWith('Мира позван в комнату')
    h.invoke.mockImplementation(async () => ({ username: 'mira', sent: false }))
    await roomLive.invite('mira', 'Мира')
    expect(h.toast).toHaveBeenLastCalledWith('Мира уже в комнате')
    h.invoke.mockRejectedValue('room:not_allowed')
    await roomLive.invite('mira', 'Мира')
    expect(h.toast).toHaveBeenLastCalledWith('Этого человека нельзя позвать: он не в друзьях или закрыл приглашения')
  })
})

describe('тексты ошибок', () => {
  it('каждый код сервера — человеческий текст, а не код', () => {
    for (const code of ['forbidden', 'full', 'already_open', 'not_allowed', 'closed', 'not_member', 'bad_index', 'no_user', 'not_found', 'self', 'too_many', 'no_live', 'signed_out']) {
      const text = roomErrorText(code)
      expect(text).toMatch(/[а-яё]/i)
      expect(text).not.toContain(code)
    }
  })

  it('ошибка команды Rust: room:<код>, no_live, готовый текст про сеть, неизвестный код', () => {
    expect(failText('room:full')).toBe('В комнате нет мест')
    expect(failText(new Error('no_live'))).toBe('Нет связи с сервером — комната подключится, когда она появится')
    expect(failText('Нет связи с сервером Sonar')).toBe('Нет связи с сервером Sonar')
    expect(failText('room:something_new')).toBe('Не получилось: попробуй ещё раз')
  })

  it('места: свой Deep или уже больше бесплатного — лимит Deep, иначе бесплатный', () => {
    const limit = { free: 4, deep: 8 }
    expect(roomCapacity(limit, 2, false)).toBe(4)
    expect(roomCapacity(limit, 2, true)).toBe(8)
    expect(roomCapacity(limit, 5, false)).toBe(8)
  })
})

const mira = { username: 'mira', display_name: null, avatar_url: null }

describe('чужой снимок и неподтверждённые действия', () => {
  beforeEach(async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    h.invoke.mockClear()
  })

  it('снимок не новее последнего (повтор после join, опрос REST) не стирает предсказание и не гасит откат', () => {
    vi.useFakeTimers()
    roomLive.op({ type: 'seek', position_ms: 5000 })
    live({ type: 'room.state', room: room({ rev: 1 }) })
    expect(roomLive.room?.anchor.position_ms).toBe(5000)
    expect(roomLive.room?.rev).toBe(2)
    vi.advanceTimersByTime(PREDICT_TTL_MS + 1) // таймер отката всё ещё идёт
    expect(roomLive.room?.rev).toBe(1)
  })

  it('сервер принял первое из двух моих действий — второе накатывается поверх его снимка', () => {
    roomLive.op({ type: 'seek', position_ms: 5000 })
    roomLive.op({ type: 'queue.add', ref: 'sc:3' })
    expect(roomLive.room?.rev).toBe(3)
    live({ type: 'room.state', room: room({ rev: 2, anchor: { server_ts_ms: 2000, position_ms: 5000 } }) })
    expect(roomLive.room?.rev).toBe(3)
    expect(roomLive.room?.anchor.server_ts_ms).toBe(2000)
    expect(roomLive.room?.queue.map((q) => q.ref)).toEqual(['sc:1', 'sc:2', 'sc:3'])
    live({ type: 'room.state', room: room({ rev: 3, anchor: { server_ts_ms: 2000, position_ms: 5000 }, queue: [...room().queue, { ref: 'sc:3', added_by: 'me' }] }) })
    expect(roomLive.room?.queue).toHaveLength(3) // подтверждено — второй раз не добавляется
    expect(roomLive.room?.rev).toBe(3)
  })

  it('чужое действие пришло раньше моего: моё остаётся поверх, пока сервер не ответил, а откат всё равно придёт', () => {
    vi.useFakeTimers()
    roomLive.op({ type: 'queue.add', ref: 'sc:3' })
    roomLive.op({ type: 'queue.add', ref: 'sc:4' })
    live({ type: 'room.state', room: room({ rev: 2, djs: ['mira'], members: [...room().members, mira] }) })
    expect(roomLive.room?.queue.map((q) => q.ref)).toEqual(['sc:1', 'sc:2', 'sc:4']) // первое «съедено» ревизией
    vi.advanceTimersByTime(PREDICT_TTL_MS + 1)
    expect(roomLive.room?.rev).toBe(2)
    expect(roomLive.room?.queue).toHaveLength(2)
  })
})

describe('выход не теряется', () => {
  it('гость остаётся на экране до подтверждения, отказ допускает повтор, старый GET игнорируется', async () => {
    await roomLive.accept('r1')
    const guest = room({ host: 'mira', leader: 'mira', members: [...room().members, mira] })
    live({ type: 'room.state', room: guest })
    h.invoke.mockClear()
    roomLive.op({ type: 'leave' })
    roomLive.op({ type: 'leave' })
    expect(sent()).toEqual([{ type: 'room.leave', room: 'r1' }])
    live({ type: 'room.error', room: 'r1', code: 'forbidden' })
    expect(roomLive.room?.id).toBe('r1')
    expect(h.finishRoom).not.toHaveBeenCalled()
    roomLive.op({ type: 'leave' })
    expect(sent()).toHaveLength(2)
    let reply!: (value: unknown) => void
    h.invoke.mockImplementationOnce(() => new Promise(resolve => { reply = resolve }))
    const load = roomLive.load()
    live({ type: 'room.state', room: { ...guest, rev: 2, members: [mira] } })
    reply({ rooms: [guest], invites: [] })
    await load
    expect(roomLive.room).toBeNull()
    expect(h.finishRoom).toHaveBeenCalledTimes(1)
  })

  it('обрыв и неполный ответ сохраняют пульт, полный список без комнаты подтверждает выход', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    for (const result of [null, {}, { rooms: [null] }]) {
      h.invoke.mockResolvedValueOnce(result)
      await roomLive.load()
      expect(roomLive.room?.id).toBe('r1')
    }
    h.invoke.mockResolvedValueOnce({ rooms: [], invites: [] })
    await roomLive.load()
    expect(roomLive.room).toBeNull()
    expect(h.finishRoom).toHaveBeenCalledTimes(1)
  })

  it('пустой список не отменяет более свежий снимок живого канала', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    let reply!: (value: unknown) => void
    h.invoke.mockImplementationOnce(() => new Promise(resolve => { reply = resolve }))
    const load = roomLive.load()
    live({ type: 'room.state', room: room({ rev: 2 }) })
    reply({ rooms: [], invites: [] })
    await load
    expect(roomLive.room?.rev).toBe(2)
  })

  it('нет связи: тост с текстом, после переподключения room.leave уходит снова, пока сервер не подтвердит', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room({ host: 'mira', leader: 'mira', members: [...room().members, mira] }) })
    h.invoke.mockReset().mockRejectedValue('no_live')
    roomLive.leave()
    await flush()
    expect(roomLive.room).toBeNull()
    expect(h.toast).toHaveBeenCalledWith('Нет связи с сервером — комната подключится, когда она появится')

    h.invoke.mockReset().mockImplementation(async (cmd: string) => (cmd === 'room_api' ? { rooms: [room({ host: 'mira', members: [...room().members, mira] })], invites: [] } : undefined))
    h.handlers['live-state']({ payload: true })
    await flush()
    expect(sent()).toContainEqual({ type: 'room.leave', room: 'r1' })
    expect(sent()).not.toContainEqual({ type: 'room.join', transport_version: 2, room: 'r1' })
    expect(roomLive.room).toBeNull() // REST всё ещё видит меня в комнате, но выходящую заново не открываем

    live({ type: 'room.state', room: room({ rev: 2, host: 'mira', leader: 'mira', members: [mira] }) }) // сервер: меня там нет
    h.invoke.mockClear()
    h.handlers['live-state']({ payload: true })
    await flush()
    expect(sent().some((m) => m.type === 'room.leave')).toBe(false)
  })

  it('«не участник» в ответ на повторный выход — тоже подтверждение, без тоста', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room({ host: 'mira', leader: 'mira', members: [...room().members, mira] }) })
    roomLive.leave()
    h.toast.mockClear()
    live({ type: 'room.error', room: 'r1', code: 'not_member' })
    h.invoke.mockClear()
    h.handlers['live-state']({ payload: true })
    await flush()
    expect(sent().some((m) => m.type === 'room.leave')).toBe(false)
    expect(h.toast).not.toHaveBeenCalled()
  })

  it('передумали и вошли в ту же комнату снова — выход отменяется', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room({ host: 'mira', leader: 'mira', members: [...room().members, mira] }) })
    roomLive.leave()
    await roomLive.accept('r1')
    h.invoke.mockClear()
    h.handlers['live-state']({ payload: true })
    await flush()
    expect(sent().some((m) => m.type === 'room.leave')).toBe(false)
  })
})

describe('нас убрали, пока не было связи', () => {
  it('room.error not_member после переподключения — комната забыта, плеер отпущен', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room({ host: 'mira', leader: 'mira', members: [...room().members, mira] }) })
    h.stop.mockClear()
    h.handlers['live-state']({ payload: true })
    await flush()
    live({ type: 'room.error', room: 'r1', code: 'not_member' })
    expect(roomLive.room).toBeNull()
    expect(h.stop).toHaveBeenCalled()
    expect(h.toast).toHaveBeenCalledWith('Ты не в комнате')
    h.invoke.mockClear()
    roomLive.op({ type: 'play' })
    expect(sent()).toEqual([])
  })

  it('closed после удаления и для участника освобождает комнату', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room({ host: 'mira', leader: 'mira', members: [mira] }) })
    live({ type: 'room.error', room: 'r1', code: 'closed' })
    expect(roomLive.room).toBeNull()

    h.finishRoom.mockClear()
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    live({ type: 'room.error', room: 'r1', code: 'closed' })
    expect(roomLive.room).toBeNull()
    expect(h.finishRoom).toHaveBeenCalledTimes(1)
  })
})

describe('вход в аккаунт и офлайн', () => {
  it('вышли из аккаунта — комната забыта, плеер отпущен', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    h.stop.mockClear()
    h.session.signedIn = false
    roomLive.syncUsable() // то же делает реактивный эффект, когда `account.signedIn` меняется
    expect(roomLive.room).toBeNull()
    expect(h.stop).toHaveBeenCalled()
  })

  it('включили офлайн — то же самое', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    h.stop.mockClear()
    h.offline.on = true
    live({ type: 'pong', t0: 1, server_ts: 2 }) // первое же событие тоже замечает, что связи с аккаунтом больше нет
    expect(roomLive.room).toBeNull()
    expect(h.stop).toHaveBeenCalled()
  })
})

describe('вход по приглашению без ответа', () => {
  it('сервер молчит JOIN_TTL_MS — отступаем с понятным текстом; запоздавший снимок уже не нужен', async () => {
    vi.useFakeTimers()
    await roomLive.accept('r1')
    vi.advanceTimersByTime(JOIN_TTL_MS + 1)
    expect(h.toast).toHaveBeenCalledWith('Не получилось: попробуй ещё раз')
    live({ type: 'room.state', room: room() })
    expect(roomLive.room).toBeNull()
  })

  it('ответ пришёл вовремя — таймер не срабатывает', async () => {
    vi.useFakeTimers()
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    vi.advanceTimersByTime(JOIN_TTL_MS + 1)
    expect(roomLive.room?.id).toBe('r1')
    expect(h.toast).not.toHaveBeenCalled()
  })

  it('форма ответа GET /rooms кривая — не падаем', async () => {
    h.invoke.mockImplementation(async (cmd: string) => (cmd === 'room_api' ? { rooms: null, invites: [{ room_id: 5 }, { room_id: 'r11', from: 'mira' }] } : undefined))
    await roomLive.load()
    expect(roomLive.invites).toEqual([{ room_id: 'r11', from: 'mira' }])
    expect(roomLive.room).toBeNull()
  })
})

describe('автопереход на следующий трек', () => {
  const start = async (over: Partial<Room>) => {
    vi.useFakeTimers()
    h.cards = { 'sc:1': 30_000, 'sc:2': 30_000 }
    await roomLive.accept('r1')
    const now = roomLive.now()
    live({ type: 'room.state', room: room({ playing: true, anchor: { server_ts_ms: now, position_ms: 0 }, rev: 2, ...over }) })
    await vi.advanceTimersByTimeAsync(0) // карточки треков приходят асинхронно
    h.invoke.mockClear()
  }
  const nexts = () => sent().filter((m) => m.type === 'room.op' && (m.op as { type: string }).type === 'next')

  it('лидер: когда трек доиграл по часам сервера — один next, второй раз на тот же снимок не шлёт', async () => {
    await start({})
    await vi.advanceTimersByTimeAsync(29_000)
    expect(nexts()).toHaveLength(0)
    await vi.advanceTimersByTimeAsync(1500)
    expect(nexts()).toHaveLength(1)
    expect(roomLive.room?.pos).toBe(1) // предсказание
    await vi.advanceTimersByTimeAsync(10_000)
    expect(nexts()).toHaveLength(1)
  })

  it('не лидер (даже диджей) next не шлёт', async () => {
    await start({ leader: 'mira', members: [...room().members, mira], djs: ['me'] })
    await vi.advanceTimersByTimeAsync(60_000)
    expect(nexts()).toEqual([])
  })

  it('пауза — не переходим; последний трек — не переходим', async () => {
    await start({ playing: false })
    await vi.advanceTimersByTimeAsync(60_000)
    expect(nexts()).toEqual([])
    live({ type: 'room.state', room: room({ playing: true, pos: 1, rev: 3, anchor: { server_ts_ms: roomLive.now(), position_ms: 0 } }) })
    await vi.advanceTimersByTimeAsync(60_000)
    expect(nexts()).toEqual([])
  })
})

describe('список комнат не загрузился при живом сокете', () => {
  it('запрос упал — loadFailed, не loaded; следующий тик опроса повторяет и дотягивает список', async () => {
    vi.useFakeTimers()
    h.session.user.username = 'fresh_rooms' // чужой аккаунт — loaded сбрасывается
    let down = true
    h.invoke.mockImplementation(async (cmd: string, args: { path?: string }) => {
      if (cmd === 'live_connected') return true
      if (cmd === 'room_api' && args.path === 'config') return { room_limit: { free: 5, deep: 9 } }
      if (cmd === 'room_api') {
        if (down) throw new Error('net')
        return { rooms: [], invites: [] }
      }
      return undefined
    })
    try {
      roomLive.start()
      await vi.advanceTimersByTimeAsync(0)
      expect(roomLive.loaded).toBe(false)
      expect(roomLive.loadFailed).toBe(true)

      down = false
      await vi.advanceTimersByTimeAsync(POLL_MS)
      expect(roomLive.loaded).toBe(true)
      expect(roomLive.loadFailed).toBe(false)
    } finally {
      roomLive.stop()
      h.session.user.username = 'me'
    }
  })
})

describe('срок действия ответа комнаты', () => {
  it('список до выхода не открывает комнату снова даже после подтверждения выхода', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    let finish!: (result: unknown) => void
    h.invoke.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    const loading = roomLive.load()
    roomLive.leave()
    live({ type: 'room.state', room: room({ members: [], closed: true }) })
    finish({ rooms: [room()], invites: [] })
    await loading
    expect(roomLive.room).toBeNull()
    expect(sent().at(-1)).toEqual({ type: 'room.leave', room: 'r1' })
  })

  it('ранний GET не побеждает более новый пустой список', async () => {
    let finish!: (result: unknown) => void
    h.invoke.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    const loading = roomLive.load()
    await roomLive.load()
    finish({ rooms: [room()], invites: [] })
    await loading
    expect(roomLive.room).toBeNull()
  })

  it.each(['вход заново', 'отклонение'])('прежняя кнопка приглашения недействительна — %s', async change => {
    live({ type: 'room.invite', room_id: 'r1', from: 'mira' })
    const action = h.toast.mock.calls.at(-1)?.[2]
    if (change === 'вход заново') h.session.sessionGeneration += 2
    else roomLive.decline('r1')
    action.run()
    await flush()
    expect(h.go).not.toHaveBeenCalled()
    expect(sent()).toEqual([])
  })

  it('после повторного входа с тем же именем старый снимок не возвращается', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    h.session.sessionGeneration += 2
    await roomLive.load()
    expect(roomLive.room).toBeNull()
    expect(roomLive.tracks.size).toBe(0)
  })

  it('ошибка старой отправки не откатывает прогноз следующей комнаты', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    let fail!: (reason: Error) => void
    h.invoke.mockImplementationOnce(() => new Promise((_, reject) => { fail = reject }))
    roomLive.op({ type: 'queue.add', ref: 'sc:90' })
    roomLive.leave()
    await roomLive.accept('new')
    live({ type: 'room.state', room: room({ id: 'new' }) })
    roomLive.op({ type: 'queue.add', ref: 'sc:91' })
    fail(new Error('old'))
    await flush()
    expect(roomLive.room?.queue.at(-1)?.ref).toBe('sc:91')
  })

  it('нельзя очистить неподтверждённую очередь', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    roomLive.op({ type: 'queue.add', ref: 'sc:3' })
    roomLive.op({ type: 'queue.clear' })
    expect(roomLive.room?.queue.length).toBe(3)
    expect(sent().at(-1)?.op).toEqual({ type: 'queue.add', ref: 'sc:3' })
    live({ type: 'room.state', room: room({ rev: 2, queue: roomLive.room!.queue }) })
    roomLive.op({ type: 'queue.clear' })
    expect(sent().at(-1)).toMatchObject({ op: { type: 'queue.clear' }, client_rev: 2 })
  })

  it('закрытый ответ завершает повтор, но не открывает комнату', async () => {
    const seed = prepareSeed({ tracks: [], order: [], entryIds: [], pos: 0, positionMs: 0, playing: false, context: null }, 'empty')
    const expired = vi.fn()
    h.invoke.mockResolvedValueOnce(room({ id: 'new', closed: true }))
    expect(await roomLive.create([], { ...seed, expired })).toBe(false)
    expect(expired).toHaveBeenCalledOnce()
    expect(h.toast).toHaveBeenCalledWith('Комната закрыта')
    expect(roomLive.room).toBeNull()
    expect(sent()).toEqual([])
  })
})

describe('управление комнатой через плеер', () => {
  const setup = async (over: Partial<Room> = {}) => {
    vi.useFakeTimers()
    await roomLive.accept('r1')
    const r = room({ playing: true, speed: 1, anchor: {server_ts_ms: roomLive.now(), position_ms: 800}, members: [...room().members, mira], ...over })
    live({type:'room.state', room:r})
    h.invoke.mockClear()
    return r
  }

  it.each([{}, { host: 'mira', leader: 'mira' }])('таймер сна останавливает только это устройство, «Играть» возвращает %o', async over => {
    await setup(over)
    roomLive.transport('pause-here', 'room:r1')
    expect(h.follow.mock.calls.at(-1)?.[0].playing).toBe(false)
    expect(roomLive.room?.playing).toBe(true)
    roomLive.transport('play', 'room:r1')
    expect(h.follow.mock.calls.at(-1)?.[0].playing).toBe(true)
    expect(sent().filter(m => m.type === 'room.op')).toHaveLength(0)
  })

  it.each([{}, { host: 'mira', leader: 'mira' }])('Q02 смена выхода останавливает только это устройство %o', async over => {
    const r = await setup(over)
    roomLive.transport('output-lost', 'room:old')
    expect(roomLive.localPaused).toBe(false)
    roomLive.transport('output-lost', 'room:r1')
    expect(roomLive.localPaused).toBe(true)
    expect(roomLive.room?.playing).toBe(true)
    for (const rev of [2, 3]) {
      live({type: 'room.state', room: {...r, rev, pos: rev - 2}})
      expect(h.follow.mock.calls.at(-1)?.[0].playing).toBe(false)
    }
    roomLive.transport('toggle', 'room:r1')
    expect(roomLive.localPaused).toBe(false)
    expect(h.follow.mock.calls.at(-1)?.[0].playing).toBe(true)
    expect(sent().filter(m => m.type === 'room.op')).toHaveLength(0)
  })

  it('TRIAL22 потеря отправки у границы не возобновляет хоста по старому снимку', async () => {
    const r = await setup({ rev: 12 })
    h.follow.mockClear()
    h.invoke.mockRejectedValueOnce('no_live')
    for (let i = 0; i < 4; i++) roomLive.transport('pause', 'room:r1')
    await vi.advanceTimersByTimeAsync(1)
    expect(sent().filter(m => m.type === 'room.op')).toEqual([
      { type: 'room.op', room: 'r1', op: { type: 'pause', position_ms: 800 }, client_rev: 12 },
    ])
    expect(roomLive.room?.playing).toBe(false)
    await vi.advanceTimersByTimeAsync(PREDICT_TTL_MS + 5)
    // Прежний сервер не возвращает pause_check. Равная ревизия не подтверждает действие.
    live({ type: 'room.state', room: r })
    expect(roomLive.room?.playing).toBe(false)
    expect(h.follow.mock.calls.every(([s]) => !s.playing)).toBe(true)
    expect(sent().some(m => m.type === 'room.join' && m.pause_check)).toBe(true)
    live({ type: 'room.state', room: { ...r, rev: 13, playing: false } })
    roomLive.transport('play', 'room:r1')
    expect(sent().filter(m => m.type === 'room.op')).toHaveLength(2)
    expect(roomLive.room?.playing).toBe(true)
  })

  it('TRIAL16 личная пауза гостя не отправляет команд и не переносит обложку в новую сессию', async () => {
    h.cards = { 'sc:1': 30000, 'sc:2': 20000 }
    const r = await setup({ host: 'mira', leader: 'mira', speed: 1.25 })
    await vi.advanceTimersByTimeAsync(1)
    for (let i = 0; i < 4; i++) roomLive.transport('pause', 'room:r1')
    expect(roomLive.localPaused).toBe(true)
    expect(roomLive.tracks.get('sc:1')?.ref).toBe('sc:1')
    live({ type: 'room.state', room: { ...r, rev: 2, pos: 1 } })
    live({ type: 'room.state', room: { ...r, rev: 2, pos: 1 } })
    expect(h.follow.mock.calls.at(-1)?.[0].playing).toBe(false)
    expect(sent().filter(m => m.type === 'room.op')).toHaveLength(0)
    h.session.sessionGeneration++
    await roomLive.load()
    expect(roomLive.localPaused).toBe(false)
    expect(roomLive.tracks.size).toBe(0)
    expect(roomLive.room).toBeNull()
    expect(h.stop).toHaveBeenCalled()
    live({ type: 'room.state', room: { ...r, rev: 3 } })
    expect(roomLive.room).toBeNull()
  })

  it('двойное нажатие хоста с переданным пультом отправляет две разные ревизии и не стартует после TTL', async () => {
    const r = await setup({leader:'mira', playing:false})
    roomLive.transport('toggle')
    roomLive.transport('toggle')
    expect(sent()).toEqual([
      {type:'room.op',room:r.id,op:{type:'play'},client_rev:1},
      {type:'room.op',room:r.id,op:{type:'pause', position_ms:800},client_rev:2},
    ])
    live({type:'room.state',room:{...r,rev:2,playing:true}})
    await vi.advanceTimersByTimeAsync(30000)
    expect(roomLive.room?.playing).toBe(false)
    expect(h.follow.mock.calls.at(-1)?.[0].playing).toBe(false)
    expect(sent().filter(m => m.type === 'room.op')).toHaveLength(2)
    live({type:'room.state', room:{...r,rev:3}})
    expect(roomLive.room?.playing).toBe(false)
  })

  it('гость остаётся на личной паузе после двух смен трека, общей паузы, reconnect и play', async () => {
    const r = await setup({host:'mira',leader:'mira',djs:['me']})
    roomLive.transport('pause')
    expect(roomLive.localPaused).toBe(true)
    expect(roomLive.room?.playing).toBe(true)
    for (const [rev, playing, pos] of [[2,true,1],[3,false,1],[4,true,0]] as const) {
      live({type:'room.state', room:{...r,rev,playing,pos}})
      expect(h.follow.mock.calls.at(-1)?.[0].playing).toBe(false)
    }
    h.handlers['live-state']({payload:true})
    await vi.advanceTimersByTimeAsync(30000)
    expect(roomLive.localPaused).toBe(true)
    expect(sent().some(m => m.type === 'room.op')).toBe(false)
    roomLive.transport('play')
    expect(roomLive.localPaused).toBe(false)
    expect(h.follow.mock.calls.at(-1)?.[0].playing).toBe(true)
    expect(h.resyncNow).toHaveBeenCalledOnce()
    roomLive.transport('pause')
    live({type:'room.state',room:{...r,rev:5,playing:false}})
    roomLive.transport('toggle')
    expect(roomLive.localPaused).toBe(false)
    expect(h.follow.mock.calls.at(-1)?.[0].playing).toBe(false)
    roomLive.transport('pause')
    roomLive.leave()
    expect(roomLive.localPaused).toBe(false)
  })

  it('клавиши проверяют комнату и владельца, seek не возобновляет общую паузу', async () => {
    await setup({playing:false})
    roomLive.transport('next', 'room:other')
    roomLive.transport('seek', 'room:r1', NaN)
    expect(sent()).toEqual([])
    roomLive.transport('seek', 'room:r1', 1500.35)
    expect(sent()).toEqual([{type:'room.op',room:'r1',client_rev:1,op:{type:'seek',position_ms:1500}}])
    expect(roomLive.room?.playing).toBe(false)
    h.session.sessionGeneration++
    roomLive.transport('play', 'room:r1')
    expect(sent()).toHaveLength(1)
  })

  it('диджей меняет скорость только по подтверждённой версии и до отзыва роли', async () => {
    const r = await setup({host:'mira',leader:'mira',djs:['me']})
    roomLive.op({type:'speed.set', speed:1.25})
    roomLive.op({type:'speed.set', speed:1.75})
    expect(sent()).toEqual([{type:'room.op',room:'r1',client_rev:1,op:{type:'speed.set',speed:1.25}}])
    live({type:'room.state',room:{...r, rev:2, djs:[]}})
    roomLive.op({type:'speed.set',speed:0.9})
    expect(sent()).toHaveLength(1)
    expect(roomLive.room?.speed).toBe(1)
  })

  it('R6 без ответа на finish повторяет ту же ревизию и после подтверждения останавливается', async () => {
    roomLive.blendProtocol = true
    try {
      const r = await setup({blend:{
        stage:'armed',id:'b4',a_end_ms:1000,ready:['me','mira'],version:1,a:'q0',b:'q1',
        a_out_ms:500,b_in_ms:0,b_end_ms:30000,duration_ms:500,start_ms:roomLive.now()-300,
        rates:[1,1],gains:Array.from({length:33}, (_,i)=>[Math.cos(Math.PI*i/64),Math.sin(Math.PI*i/64)]),
      }})
      const finish = {type:'room.op',room:r.id,client_rev:1,op:{type:'blend.finish',id:'b4'}}
      await vi.advanceTimersByTimeAsync(210)
      expect(sent()).toEqual([finish])
      live({type:'room.state',room:r})
      await vi.advanceTimersByTimeAsync(3000)
      expect(sent()).toEqual([finish,finish])
      live({type:'room.state',room:{...r,blend:undefined,rev:2,pos:1}})
      await vi.advanceTimersByTimeAsync(6000)
      expect(sent()).toEqual([finish,finish])
    } finally { roomLive.blendProtocol = false }
  })

  it('время до конца учитывает общую скорость и оставшееся ожидание старта', async () => {
    h.cards = {'sc:1':30000}
    const r = await setup({speed:1.25,anchor:{server_ts_ms:roomLive.now()+500,position_ms:0}})
    await vi.advanceTimersByTimeAsync(24499)
    expect(sent()).toEqual([])
    await vi.advanceTimersByTimeAsync(1)
    expect(sent()).toEqual([{type:'room.op',room:r.id,client_rev:1,op:{type:'next'}}])
  })
})

it('ответ stale на паузу не запускает плеер до прихода актуального снимка', async () => {
  await roomLive.accept('r1')
  live({type: 'room.state', room: room({ playing: true })})
  roomLive.transport('pause')
  h.follow.mockClear()
  live({type: 'room.error', room: 'r1', code: 'stale'})
  live({type: 'room.state', room: room({rev: 1, playing: true})})
  expect(roomLive.room?.playing).toBe(false)
  live({type: 'room.state', room: room({rev: 2, playing: false})})
  expect(h.follow.mock.calls.every(([r]) => !r.playing)).toBe(true)
  expect(roomLive.room?.rev).toBe(2)
})

it('до подтверждения перехода к концу трека ведущий не отправляет следующий', async () => {
  vi.useFakeTimers()
  h.cards = {'sc:1':30000}
  await roomLive.accept('r1')
  const anchor = {server_ts_ms:roomLive.now(),position_ms:0}
  live({type:'room.state', room:room({playing:true,anchor})})
  await vi.advanceTimersByTimeAsync(0)
  h.invoke.mockClear()
  roomLive.transport('seek', 'room:r1', 30000)
  await vi.advanceTimersByTimeAsync(5)
  expect(sent()).toHaveLength(1)
  live({type:'room.state',room:room({rev:2,playing:true,anchor:{...anchor,position_ms:30000}})})
  await vi.advanceTimersByTimeAsync(5)
  expect(sent().filter(m => (m.op as { type:string })?.type === 'next')).toHaveLength(1)
})

it('чужая правка перед stale не подтверждает паузу хоста', async () => {
  await roomLive.accept('r1')
  const liveRoom = room({playing:true, rev:7})
  live({type:'room.state', room:liveRoom})
  roomLive.transport('pause')
  h.follow.mockClear()
  const foreign = {...liveRoom, rev:8, queue:[...liveRoom.queue,{ref:'sc:4',added_by:'mira'}]}
  live({type:'room.state',room:foreign})
  expect(roomLive.room?.queue).toHaveLength(3)
  expect(roomLive.room?.playing).toBe(false)
  live({type:'room.error',room:'r1',code:'stale'})
  expect(h.follow.mock.calls.every(([r]) => !r.playing)).toBe(true)
  live({type:'room.state',room:foreign})
  expect(roomLive.room?.playing).toBe(true)
  expect(roomLive.room?.rev).toBe(8)
})

it('после потери pause учитывает равную ревизию только для свежей сверки', async () => {
  vi.useFakeTimers()
  await roomLive.accept('r1')
  const state = {type:'room.state',room:room({playing:true,rev:5})}
  live(state)
  roomLive.transport('pause')
  await vi.advanceTimersByTimeAsync(PREDICT_TTL_MS + 1)
  const first = sent().at(-1)?.pause_check
  expect(first).toMatch(/^[a-zA-Z0-9-]{1,64}$/)
  h.handlers['live-state']({payload:true})
  const check = sent().filter(m => m.type === 'room.join').at(-1)?.pause_check
  expect(check).not.toEqual(first)
  live(state)
  live({...state,pause_check:first})
  expect(roomLive.room?.playing).toBe(false)
  live({...state,pause_check:check})
  expect(roomLive.room?.playing).toBe(true)
  expect(h.toast).toHaveBeenCalledWith('Не удалось поставить комнату на паузу. Попробуй ещё раз.')
  roomLive.transport('pause')
  live({...state,pause_check:check})
  expect(roomLive.room?.playing).toBe(false)
})

describe('пароль комнаты', () => {
  it('при опечатке даёт повторить вход, в сокет отправляет только подписку', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.error', room: 'r1', code: 'password_required' })
    expect(roomLive.entryId).toBe('r1')
    h.invoke.mockRejectedValueOnce('room:wrong_password')
    await roomLive.enterWithPassword('r1', 'mistyped')
    expect(roomLive.entryId).toBe('r1')
    expect(roomLive.room).toBeNull()
    const joined = room({ host: 'friend', members: [...room().members, { username: 'friend', display_name: 'Друг', avatar_url: null }] })
    h.invoke.mockResolvedValueOnce(joined)
    await roomLive.enterWithPassword('r1', 'synthetic')
    expect(roomLive.entryId).toBeNull()
    expect(roomLive.room?.id).toBe('r1')
    expect(sent()).toEqual(Array(2).fill({ type: 'room.join', room: 'r1', transport_version: 2 }))
    expect(JSON.stringify(h.toast.mock.calls)).not.toMatch(/mistyped|synthetic/)
  })

  it('не принимает поздний результат после смены сессии', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.error', room: 'r1', code: 'password_required' })
    h.invoke.mockResolvedValueOnce(room())
    const pending = roomLive.enterWithPassword('r1', 'synthetic')
    h.offline.on = true
    roomLive.syncUsable()
    h.offline.on = false
    await pending
    expect(roomLive.room).toBeNull()
    expect(roomLive.entryId).toBeNull()
    expect(sent()).toHaveLength(1)
  })

  it('ROOM-03. Только хост с актуальной ревизией исключает участника, старый ответ не возвращает комнату', async () => {
    await roomLive.accept('r1')
    const start = room({ members: [...room().members, mira] })
    live({ type: 'room.state', room: start })
    expect(await roomLive.removeMember('r1', 'me', 1)).toBe(false)
    expect(await roomLive.removeMember('r1', 'other', 1)).toBe(false)
    expect(await roomLive.removeMember('r1', 'mira', 2)).toBe(false)
    h.invoke.mockRejectedValueOnce('room:not_member')
    expect(await roomLive.removeMember('r1', 'mira', 1)).toBe(false)
    expect(h.toast).toHaveBeenLastCalledWith('Этого участника уже нет в комнате')
    expect(roomLive.room?.id).toBe('r1')
    const updated = room({ rev: 2 })
    h.invoke.mockResolvedValueOnce(updated)
    expect(await roomLive.removeMember('r1', 'mira', 1)).toBe(true)
    expect(h.invoke).toHaveBeenCalledWith('room_api', { method: 'POST', path: 'rooms/r1/remove', body: { username: 'mira', rev: 1 } })
    live({ type: 'room.state', room: start })
    expect(roomLive.room?.members).toEqual(updated.members)
    live({ type: 'room.state', room: { ...start, rev: 3 } })
    h.invoke.mockResolvedValueOnce(room({ rev: 4 }))
    const late = roomLive.removeMember('r1', 'mira', 3)
    h.session.sessionGeneration++
    expect(await late).toBe(false)
    expect(roomLive.room?.rev).toBe(3)
  })

  it('ROOM-03. Гость завершает комнату после исключения на другом устройстве', async () => {
    await roomLive.accept('r1')
    const start = room({ host: 'mira', leader: 'mira', members: [...room().members, mira] })
    live({ type: 'room.state', room: start })
    expect(await roomLive.removeMember('r1', 'mira', 1)).toBe(false)
    live({ type: 'room.state', room: { ...start, members: [mira], rev: 2 } })
    expect(roomLive.room).toBeNull()
    live({ type: 'room.state', room: start })
    expect(roomLive.room).toBeNull()
  })

  it('хост меняет вход по отдельной версии, гость не отправляет запрос', async () => {
    expect(await roomLive.access('r1')).toBeNull()
    expect(h.invoke).not.toHaveBeenCalled()
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    const state = { version: 3, paused: false, password_required: true }
    h.invoke.mockResolvedValueOnce(state)
    expect(await roomLive.access('r1', { version: 2, password: 'synthetic' })).toEqual(state)
    expect(h.invoke).toHaveBeenCalledWith('room_api', { method: 'POST', path: 'rooms/r1/access', body: { version: 2, password: 'synthetic' } })
    h.invoke.mockResolvedValueOnce({ version: 4, paused: false })
    expect(await roomLive.access('r1')).toBeNull()
  })
})

it('Q03 смена ведущего ждёт сервера, повтор после reconnect не возвращает пульт', async () => {
  const start = room({ members: [...room().members, { username: 'mira', display_name: null, avatar_url: null }] })
  await roomLive.accept('r1')
  live({ type: 'room.state', room: start })
  roomLive.op({ type: 'leader.set', username: 'mira' })
  expect(sent().at(-1)).toMatchObject({ type: 'room.op', client_rev: 1 })
  expect(roomLive.room?.leader).toBe('me')
  const handed = { ...start, leader: 'mira', rev: 2 }
  live({ type: 'room.state', room: handed })
  const restored = { ...start, rev: 3 }
  live({ type: 'room.state', room: restored })
  const followed = h.follow.mock.calls.length
  live({ type: 'room.state', room: handed })
  live({ type: 'room.state', room: restored })
  expect(roomLive.room?.leader).toBe('me')
  expect(h.follow).toHaveBeenCalledTimes(followed)
})

it('Q06 выдача прав не опережает подтверждение', async () => {
  const start = room({ members: [...room().members, { username: 'mira', display_name: null, avatar_url: null }] })
  await roomLive.accept('r1')
  live({ type: 'room.state', room: start })
  roomLive.op({ type: 'dj.set', username: 'mira', on: true })
  expect(roomLive.room?.djs).toEqual([])
  live({ type: 'room.state', room: { ...start, rev: 2, djs: ['mira'] } })
  expect(roomLive.room?.djs).toEqual(['mira'])
})

it('Q06 после отзыва гость не может править очередь, в том числе со старой кнопки', async () => {
  const guest = room({ host: 'mira', leader: 'mira', djs: ['me'],
    members: [...room().members, { username: 'mira', display_name: null, avatar_url: null }] })
  await roomLive.accept('r1')
  live({ type: 'room.state', room: guest })
  const edit = () => roomLive.op({ type: 'queue.add', ref: 'sc:9' })
  edit()
  expect(sent().at(-1)).toMatchObject({ type: 'room.op', client_rev: 1 })
  live({ type: 'room.state', room: { ...guest, djs: [], rev: 2 } })
  live({ type: 'room.state', room: guest })
  edit()
  expect(sent().filter(s => s.type === 'room.op')).toHaveLength(1)
  expect(roomLive.room?.queue).toHaveLength(2)
})

it('Q07 намерение фиксируется до запроса входа и сохраняется после повтора ответа', async () => {
  h.intent = 5
  await roomLive.accept('r1')
  h.intent = 6
  live({ type: 'room.state', room: room() })
  live({ type: 'room.state', room: room({ rev: 2 }) })
  expect(h.follow.mock.calls.map(([, intent]) => intent)).toEqual([5, 5])
})

it('Q04–06 изменения вступают в силу после подтверждения, отзыв немедленно убирает предложения и возможность добавить трек', async () => {
  const guest = room({ host: 'mira', leader: 'mira',
    members: [{ ...room().members[0], queue_editor: true },
      { username: 'mira', display_name: null, avatar_url: null, queue_editor: false }],
    queue: room().queue.map((item, i) => ({ ...item, entry_id: 'q' + i })) })
  await roomLive.accept('r1')
  live({ type: 'room.state', room: guest })
  const vote = { type: 'queue.vote', entry_id: 'q1', on: true } as const
  roomLive.op(vote)
  expect(sent().at(-1)).toEqual({ type: 'room.op', room: 'r1', op: vote, client_rev: 1 })
  expect(roomLive.room?.rev).toBe(1)
  const voted = { ...guest, members: [{ ...guest.members[0], vote_entry: 'q1' }, guest.members[1]], rev: 2 }
  live({ type: 'room.state', room: voted })
  const ready = { type: 'queue.ready', entry_id: 'q1', ready: false } as const
  roomLive.op(ready)
  expect(sent().at(-1)).toEqual({ type: 'room.op', room: 'r1', op: ready, client_rev: 2 })
  expect(roomLive.room?.rev).toBe(2)
  const suggested = { type: 'room.suggested', room: 'r1', by: 'mira', ref: 'sc:9' }
  live(suggested)
  expect(roomLive.suggestions).toHaveLength(1)
  const revoked = { ...voted, members: [{ ...voted.members[0], queue_editor: false }, guest.members[1]], rev: 3 }
  live({ type: 'room.state', room: revoked })
  expect(roomLive.suggestions).toHaveLength(0)
  live(suggested)
  live({ type: 'room.state', room: guest })
  expect(roomLive.suggestions).toHaveLength(0)
  roomLive.op({ type: 'queue.add', ref: 'sc:9' })
  expect(sent().filter(message => message.type === 'room.op')).toHaveLength(2)
})

it('Q06 пропущенный отзыв восстанавливается из ответа forbidden и текущего снимка', async () => {
  const start = room({ host: 'mira', leader: 'mira',
    members: [{ ...room().members[0], queue_editor: true },
      { username: 'mira', display_name: null, avatar_url: null, queue_editor: false }] })
  await roomLive.accept('r1')
  live({ type: 'room.state', room: start })
  const add = () => roomLive.op({ type: 'queue.add', ref: 'sc:99' })
  add()
  expect(roomLive.room?.queue).toHaveLength(3)
  live({ type: 'room.error', code: 'forbidden', room: 'r1' })
  const members = start.members.map(m => ({ ...m, queue_editor: false }))
  live({ type: 'room.state', room: { ...start, members, rev: 2 } })
  expect(roomLive.room?.queue).toHaveLength(2)
  add()
  expect(sent().filter(s => s.type === 'room.op')).toHaveLength(1)
})

it('Q03 повтор входа в активную комнату не разрешает старому ответу вернуть пульт', async () => {
  const first = room({ members: [...room().members, { username: 'mira', display_name: null, avatar_url: null }] })
  await roomLive.accept('r1')
  live({ type: 'room.state', room: first })
  live({ type: 'room.state', room: { ...first, leader: 'mira', rev: 2 } })
  await roomLive.accept('r1')
  live({ type: 'room.state', room: first })
  expect(roomLive.room?.leader).toBe('mira')
  expect(roomLive.room?.rev).toBe(2)
})

it('Q07 двойной клик по приглашению не обновляет момент личного намерения', async () => {
  h.intent = 7
  await roomLive.accept('r1')
  h.intent = 8
  await roomLive.accept('r1')
  live({ type: 'room.state', room: room() })
  expect(h.follow).toHaveBeenLastCalledWith(expect.objectContaining({ id: 'r1' }), 7)
})

describe('Q08 подборка из общей очереди', () => {
  const start = () => room({
    host: 'mira', leader: 'mira', members: [...room().members, { username: 'mira', display_name: null, avatar_url: null }],
    queue: ['sc:1', 'sc:2', 'sc:1', 'sc:3', 'local:personal'].map((ref, i) => ({ ref, added_by: 'mira', entry_id: 'r' + i })),
  })
  async function enter() {
    h.cards = { 'sc:1': 100, 'sc:2': -10, 'sc:3': 200, 'local:personal': 100, 'sc:4': 20 }
    await roomLive.accept('r1')
    live({ type: 'room.state', room: start() })
    await vi.waitFor(() => expect(roomLive.tracks.has('sc:1')).toBe(true))
  }
  function left() {
    const { members, queue } = start()
    live({ type: 'room.state', room: { ...start(), rev: 2, members: members.slice(1),
      queue: [...queue.slice(0, 3), { ref: 'sc:4', entry_id: 'r6', added_by: 'mira' }] } })
  }

  it('только после подтверждённого выхода, без чужих имён, удалённых строк и новых добавлений', async () => {
    await enter()
    roomLive.op({ type: 'leave' })
    expect(roomSelection.current).toBeNull()
    left()
    expect(roomSelection.current?.tracks.map(t => t.ref)).toEqual(['sc:1'])
    expect(JSON.stringify(roomSelection.current)).not.toContain('mira')
    expect(JSON.stringify(roomSelection.current)).not.toContain('scope-a')
    await roomLive.accept('next')
    expect(roomSelection.current).toBeNull()
    left()
    expect(roomSelection.current).toBeNull()
  })

  it('закрытие хостом при действующем участии оставляет только доступные треки', async () => {
    await enter()
    live({ type: 'room.state', room: { ...start(), rev: 2, closed: true } })
    expect(roomSelection.current?.tracks.map(t => t.ref)).toEqual(['sc:1', 'sc:3'])
    h.session.sessionGeneration += 2
    expect(roomSelection.current).toBeNull()
  })

  it('исключение без явного выхода не открывает подборку', async () => {
    await enter()
    left()
    expect(roomSelection.current).toBeNull()
  })

  it.each(['private', 'returned', 'hidden', 'unknown', 'offline', 'expired', 'revoked', 'unverified'])('при ограничении %s подборки нет', async issue => {
    await enter()
    if (issue === 'private' || issue === 'returned') privateSession.set(true)
    if (issue === 'returned') privateSession.set(false)
    if (issue === 'hidden') h.scope.visibility = 'nobody'
    if (issue === 'unknown') h.scope.visibility = 'unknown'
    if (issue === 'expired') h.scope.stamp = 'scope-b'
    if (issue === 'unverified') h.scope.loaded = false
    if (issue === 'offline') { h.offline.on = true; roomLive.syncUsable() }
    if (issue === 'revoked') live({ type: 'room.error', code: 'not_member', room: 'r1' })
    live({ type: 'room.state', room: { ...start(), rev: 2, closed: true } })
    expect(roomSelection.current).toBeNull()
  })
})


describe('явная передача каталожной очереди в открытую комнату', () => {
  it('локальный снимок до входа не передаётся сам; подтверждение отправляет одну staged очередь', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    roomLive.batchProtocol = true
    expect(roomLive.personalBatch?.refs).toEqual(['sc:9','sc:9'])
    expect(h.invoke.mock.calls.filter(c => c[0] === 'room_api' && String(c[1]?.path).includes('/queue/'))).toHaveLength(0)
    const result = room({ rev:2, queue:[...room().queue,{ref:'sc:9',added_by:'me'},{ref:'sc:9',added_by:'me'}] })
    h.invoke.mockImplementation(async (cmd:string,args:{path?:string;body?:Record<string,unknown>}) => {
      if (cmd === 'room_api' && args.path?.endsWith('/part')) return {part:args.body?.part,total:args.body?.total}
      if (cmd === 'room_api' && args.path?.endsWith('/finish')) return {status:'appended',count:2,room:result}
      return undefined
    })
    const pending = roomLive.submitPersonalBatch()
    expect(confirm.current?.preview?.lines).toEqual(['sc:9','sc:9'])
    confirm.answer(true)
    await pending
    expect(roomLive.room?.queue).toEqual(result.queue)
    expect(roomLive.room?.anchor).toEqual(room().anchor)
    const posts = h.invoke.mock.calls.filter(c => c[0] === 'room_api' && String(c[1]?.path).includes('/queue/'))
    expect(posts).toHaveLength(2)
    expect(posts[0][1].body.refs).toEqual(['sc:9','sc:9'])
    expect(posts[1][1].body.mode).toBe('append')
  })
  it('не передаёт снимок при смене комнаты во время подтверждения', async () => {
    await roomLive.accept('r1')
    live({type:'room.state',room:room()})
    roomLive.batchProtocol=true
    const pending=roomLive.submitPersonalBatch()
    roomLive.leave()
    confirm.answer(true)
    await pending
    expect(h.invoke.mock.calls.filter(c=>c[0]==='room_api' && String(c[1]?.path).includes('/queue/'))).toHaveLength(0)
    expect(roomLive.personalBatch).toBeNull()
  })
})
