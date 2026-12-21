import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const h = vi.hoisted(() => ({
  handlers: {} as Record<string, (e: { payload: unknown }) => void>,
  invoke: vi.fn(),
  toast: vi.fn(),
  go: vi.fn(),
  forgetRoom: vi.fn(),
  follow: vi.fn(),
  stop: vi.fn(),
  resyncNow: vi.fn(),
  /** Карточки треков, которые «знает» кэш (ref → длительность). */
  cards: {} as Record<string, number>,
  session: { signedIn: true, user: { username: 'me' } },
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
vi.mock('../dm/dm-live.svelte', () => ({ dmLive: { active: 'test' } }))
vi.mock('../offline.svelte', () => ({ offline: h.offline }))
vi.mock('../toast.svelte', () => ({ toast: { show: (...a: unknown[]) => h.toast(...a) } }))
vi.mock('../i18n.svelte', () => ({ lang: () => 'ru', t: (s: string, p?: Record<string, string>) => (p ? s.replace(/\{(\w+)\}/g, (_, k) => p[k]) : s) }))
vi.mock('../api', () => ({
  api: {
    cachedTracks: async (refs: string[]) => refs.filter((r) => r in h.cards).map((ref) => ({ ref, title: ref, artist: 'a', duration_ms: h.cards[ref] })),
    fillTracks: async () => ({ tracks: [], failed: [] }),
  },
}))
vi.mock('../../app/router.svelte', () => ({ router: { forgetRoom: h.forgetRoom, go: (...a: unknown[]) => h.go(...a) } }))
vi.mock('./room-playback.svelte', () => ({
  RoomPlayback: class {
    follow = h.follow
    stop = h.stop
    resyncNow = h.resyncNow
  },
}))

import { failText, JOIN_TTL_MS, POLL_MS, PREDICT_TTL_MS, roomCapacity, roomErrorText, roomLive } from './room-live.svelte'
import type { Room } from './room-core'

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
  h.follow.mockReset()
  h.stop.mockReset()
  h.resyncNow.mockReset()
  h.cards = {}
  h.session.signedIn = true
  h.offline.on = false
  await roomLive.listenGlobal()
  // выход из прошлого теста считаем подтверждённым — каждый тест начинает с чистого листа
  for (const id of ['r1', 'new', 'mine']) live({ type: 'room.state', room: room({ id, members: [] }) })
  for (const i of [...roomLive.invites]) roomLive.decline(i.room_id)
  h.invoke.mockClear()
  h.forgetRoom.mockClear()
})

afterEach(() => {
  vi.useRealTimers()
  h.offline.on = true
  roomLive.syncUsable()
  h.offline.on = false
})

describe('вход в комнату', () => {
  it('повторный вход до подтверждения не дублирует join и не переключает комнату', async () => {
    await roomLive.accept('r1')
    await roomLive.accept('r1')
    await roomLive.accept('r2')
    expect(sent()).toEqual([{ type: 'room.join', room: 'r1' }])
    expect(roomLive.joining).toBe(true)
    live({ type: 'room.state', room: room() })
    expect(roomLive.joining).toBe(false)
    expect(roomLive.room?.id).toBe('r1')
  })

  it('после отказа можно принять следующее приглашение', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.error', room: 'r1', code: 'closed' })
    expect(roomLive.joining).toBe(false)
    await roomLive.accept('r2')
    expect(sent().at(-1)).toEqual({ type: 'room.join', room: 'r2' })
  })

  it('room.join уходит по сокету, room.state с сервера становится комнатой и ведёт плеер', async () => {
    await roomLive.accept('r1')
    expect(sent()).toEqual([{ type: 'room.join', room: 'r1' }])
    expect(roomLive.room).toBeNull()

    live({ type: 'room.state', room: room() })

    expect(roomLive.room?.id).toBe('r1')
    expect(h.follow).toHaveBeenCalledWith(expect.objectContaining({ id: 'r1' }), false)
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
    expect(sent()).toContainEqual({ type: 'room.join', room: 'mine' })
  })

  it('создание: POST /rooms с приглашёнными, потом подписка на комнату', async () => {
    h.invoke.mockImplementation(async (cmd: string, args: { method?: string; path?: string; body?: unknown }) => {
      if (cmd === 'room_api' && args.method === 'POST') return room({ id: 'new' })
      return undefined
    })
    expect(await roomLive.create(['mira'])).toBe(true)
    expect(h.invoke).toHaveBeenCalledWith('room_api', { method: 'POST', path: 'rooms', body: { invite: ['mira'] } })
    expect(roomLive.room?.id).toBe('new')
    expect(sent()).toContainEqual({ type: 'room.join', room: 'new' })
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

  it('один POST и одна карточка в исходном чате. Первый трек ждёт room.join и остаётся на паузе', async () => {
    h.invoke.mockResolvedValueOnce(empty)
    const send = vi.fn()
    const invite = () => roomLive.inviteFromChat('d1', 'mira', 'Мира', first, send)
    const result = invite()
    expect(await invite()).toBe(false)
    expect(await result).toBe(true)
    expect(await invite()).toBe(false)
    expect(h.invoke.mock.calls.filter(([cmd]) => cmd === 'room_api')).toEqual([
      ['room_api', { method: 'POST', path: 'rooms', body: { invite: ['mira'] } }],
    ])
    expect(roomLive.invited).toEqual(['mira'])
    expect(send).toHaveBeenCalledTimes(1)
    expect(send).toHaveBeenCalledWith(expect.objectContaining({
      thread_id: 'd1', from: 'me', text: '', reply_to: null,
      attachments: [{ kind: 'room', room_id: 'new', host: 'me', title: 'Комната · Я' }],
    }))
    expect(sent()).toEqual([{ type: 'room.join', room: 'new' }])
    live({ type: 'room.state', room: empty })
    live({ type: 'room.state', room: empty })
    expect(sent().slice(1)).toEqual([{ type: 'room.op', room: 'new', op: { type: 'queue.add', ref: first.ref }, client_rev: 1 }])
    expect(roomLive.room?.playing).toBe(false)
  })

  it.each([{ ...first, ref: 'local:1234' }, { ...first, ref: 'sc:' + 'a'.repeat(198) }, { ...first, available: false }, null])(
    'не добавляет локальный, недоступный или отсутствующий трек', async (track) => {
      h.invoke.mockResolvedValueOnce(empty)
      await roomLive.create(['mira'], track)
      live({ type: 'room.state', room: empty })
      expect(sent()).toEqual([{ type: 'room.join', room: 'new' }])
    },
  )

  it('существующая комната сохраняет очередь. При отказе и sent=false карточка не отправляется', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    h.invoke.mockClear().mockRejectedValueOnce('room:not_allowed').mockResolvedValueOnce({ sent: false }).mockResolvedValueOnce({ sent: true })
    const send = vi.fn().mockResolvedValue(false)
    const invite = () => roomLive.inviteFromChat('d2', 'mira', 'Мира', first, send)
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
      h.invoke.mockResolvedValueOnce(empty)
      const result = roomLive.inviteFromChat('d3', 'mira', 'Мира', first, send)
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
    live({ type: 'room.state', room: room({ host: 'mira' }) })
    live({ type: 'room.invite', room_id: 'r2', from: 'other' })
    expect(roomLive.openFromChat('r2', 'other')).toBe(false)
    expect(roomLive.openFromChat('r1', 'mira')).toBe(true)
    expect(sent()).toEqual([{ type: 'room.join', room: 'r1' }])
  })
})

describe('операции: предсказание и откат', () => {
  beforeEach(async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    h.invoke.mockClear()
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

  it('то, что ядро запрещает (слушатель перематывает), на сервер не уходит', () => {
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

  it('закрытие ждёт ответа сервера, повторный клик и чужой rev не подтверждают его', () => {
    roomLive.op({ type: 'close' })
    roomLive.op({ type: 'close' })
    expect(roomLive.room?.closed).toBe(false)
    expect(sent()).toHaveLength(1)
    live({ type: 'room.state', room: room({ rev: 2 }) })
    expect(roomLive.closing).toBe(true)
    live({ type: 'room.error', room: 'r1', code: 'forbidden' })
    expect(roomLive.closing).toBe(false)
    expect(roomLive.room?.id).toBe('r1')
    roomLive.op({ type: 'close' })
    expect(sent()).toHaveLength(2)
    live({ type: 'room.state', room: room({ rev: 3, closed: true }) })
    expect(roomLive.room).toBeNull()
    expect(h.forgetRoom).toHaveBeenCalledTimes(1)
  })

  it('ошибка отправки и таймаут оставляют комнату и дают повторить', async () => {
    h.invoke.mockRejectedValueOnce('no_live')
    roomLive.op({ type: 'close' })
    await flush()
    expect(roomLive.closing).toBe(false)
    vi.useFakeTimers()
    roomLive.op({ type: 'close' })
    vi.advanceTimersByTime(JOIN_TTL_MS)
    expect(roomLive.closing).toBe(false)
    expect(roomLive.room?.id).toBe('r1')
    expect(h.forgetRoom).not.toHaveBeenCalled()
  })

  it('опоздавший список из REST не возвращает закрытую комнату', async () => {
    h.invoke.mockResolvedValueOnce({ rooms: [room()], invites: [] })
    const old = roomLive.load()
    live({ type: 'room.state', room: room({ rev: 2, closed: true }) })
    await old
    expect(roomLive.room).toBeNull()
    expect(h.forgetRoom).toHaveBeenCalledTimes(1)
  })

  it('после закрытия уходим со страницы и останавливаем плеер', () => {
    live({ type: 'room.state', room: room({ rev: 2, closed: true }) })
    expect(roomLive.room).toBeNull()
    expect(h.toast).toHaveBeenCalledWith('Комната закрыта')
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

  it('комната закрылась — плеер уже отпущен, просьба не уходит', async () => {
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
    expect(sent()).toContainEqual({ type: 'room.join', room: 'r1' })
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
    expect(sent()).toEqual([{ type: 'room.join', room: 'r7' }])
    expect(roomLive.invites).toEqual([])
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
    expect(sent()).toEqual([{ type: 'room.join', room: 'r7' }])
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
  it('нет связи: тост с текстом, после переподключения room.leave уходит снова, пока сервер не подтвердит', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room({ host: 'mira', leader: 'mira', members: [...room().members, mira] }) })
    h.invoke.mockReset().mockRejectedValue('no_live')
    roomLive.leave()
    await flush()
    expect(roomLive.room?.id).toBe('r1')
    expect(h.toast).toHaveBeenCalledWith('Нет связи с сервером — комната подключится, когда она появится')

    h.invoke.mockReset().mockImplementation(async (cmd: string) => (cmd === 'room_api' ? { rooms: [room({ host: 'mira', members: [...room().members, mira] })], invites: [] } : undefined))
    h.handlers['live-state']({ payload: true })
    await flush()
    expect(sent()).toContainEqual({ type: 'room.leave', room: 'r1' })
    expect(sent()).not.toContainEqual({ type: 'room.join', room: 'r1' })
    expect(roomLive.room?.id).toBe('r1') // сервер ещё не подтвердил выход
    expect(h.forgetRoom).not.toHaveBeenCalled()

    live({ type: 'room.state', room: room({ rev: 2, host: 'mira', leader: 'mira', members: [mira] }) }) // сервер: меня там нет
    expect(roomLive.room).toBeNull()
    expect(h.forgetRoom).toHaveBeenCalledTimes(1)
    h.invoke.mockClear()
    h.handlers['live-state']({ payload: true })
    await flush()
    expect(sent().some((m) => m.type === 'room.leave')).toBe(false)
  })

  it('«не участник» в ответ на повторный выход — тоже подтверждение, без ошибки', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room({ host: 'mira', leader: 'mira', members: [...room().members, mira] }) })
    roomLive.leave()
    h.toast.mockClear()
    live({ type: 'room.error', room: 'r1', code: 'not_member' })
    h.invoke.mockClear()
    h.handlers['live-state']({ payload: true })
    await flush()
    expect(sent().some((m) => m.type === 'room.leave')).toBe(false)
    expect(h.toast).toHaveBeenCalledWith('Ты вышел из комнаты')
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

  it('closed завершает комнату независимо от старого состава', async () => {
    await roomLive.accept('r1')
    live({ type: 'room.state', room: room({ host: 'mira', leader: 'mira', members: [mira] }) })
    live({ type: 'room.error', room: 'r1', code: 'closed' })
    expect(roomLive.room).toBeNull()

    await roomLive.accept('r1')
    live({ type: 'room.state', room: room() })
    live({ type: 'room.error', room: 'r1', code: 'closed' })
    expect(roomLive.room).toBeNull()
    expect(h.toast).toHaveBeenCalledWith('Комната закрыта')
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

describe('команды воспроизведения в комнате', () => {
  const guestRoom = (rev: number, playing = true, pos = 0) => room({
    rev, playing, pos, host: 'mira', leader: 'me', djs: ['me'],
    members: [...room().members, { username: 'mira', display_name: null, avatar_url: null }],
  })
  beforeEach(async () => {
    await roomLive.accept('r1')
    h.invoke.mockClear()
  })

  it('пауза хоста переживает добавление в очередь, таймаут и старое подтверждение', async () => {
    vi.useFakeTimers()
    live({ type: 'room.state', room: room({ playing: true, leader: 'other' }) })
    roomLive.command('toggle')
    roomLive.command('pause')
    expect(sent()).toEqual([expect.objectContaining({ op: expect.objectContaining({ type: 'pause' }) })])
    live({ type: 'room.state', room: room({ playing: true, rev: 2, queue: [...room().queue, { ref: 'sc:3', added_by: 'other' }] }) })
    expect(roomLive.room?.playing).toBe(false)
    await vi.advanceTimersByTimeAsync(30_000)
    expect(roomLive.room?.playing).toBe(false)
    live({ type: 'room.state', room: room({ playing: false, rev: 3 }) })
    live({ type: 'room.state', room: room({ playing: true, rev: 2 }) })
    expect(roomLive.room?.playing).toBe(false)
    roomLive.command('play')
    expect(sent()).toHaveLength(2)
    expect(roomLive.room?.playing).toBe(true)
  })

  it('пауза диджея с пультом остаётся на этом компьютере после reconnect и двух смен', () => {
    live({ type: 'room.state', room: guestRoom(1) })
    roomLive.command('pause')
    expect(roomLive.localPaused).toBe(true)
    expect(roomLive.room?.playing).toBe(true)
    h.handlers['live-state']({ payload: true })
    for (const snapshot of [guestRoom(2, true, 1), guestRoom(3, false, 1), guestRoom(4), guestRoom(5, false)]) {
      live({ type: 'room.state', room: snapshot })
      expect(h.follow).toHaveBeenLastCalledWith(expect.objectContaining({ rev: snapshot.rev }), true)
    }
    roomLive.command('toggle')
    expect(roomLive.localPaused).toBe(false)
    expect(roomLive.room?.playing).toBe(false)
    expect(sent().filter((m) => m.type === 'room.op')).toEqual([])
    roomLive.command('pause')
    roomLive.leave()
    live({ type: 'room.error', room: 'r1', code: 'not_member' })
    expect(roomLive.localPaused).toBe(false)
  })
})
