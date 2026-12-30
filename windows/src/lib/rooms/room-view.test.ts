import { render } from 'svelte/server'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import RoomView from '../../pages/social/RoomView.svelte'
import { DEFAULTS, settings } from '../settings.svelte'
import { newRoom, type Room } from './room-core'
import { roomLive } from './room-live.svelte'
import type { Track } from '../api'

function fixture() {
  const host = { username: 'mira', display_name: null, avatar_url: null }
  const room = newRoom('r1', host, ['sc:1', 'sc:2', 'sc:2'], 1000)
  room.members.push({ ...host, username: 'guest', queue_editor: true, vote_entry: 'q2', next_ready: false })
  return room
}

function page(room: Room, viewer: string, byRef = new Map<string, Track>()) {
  const noop = () => {}
  return render(RoomView, { props: {
    room, viewer, title: 'Комната', capacity: 4, names: new Map(), byRef,
    friends: [], inviting: [], invited: [], suggestions: [], localPaused: false,
    serverNow: () => 1000, onop: noop, onleave: noop, ontoggle: noop, onresync: noop,
    onsuggestion: noop, oninvite: async () => false,
  } }).body
}

beforeEach(() => { vi.stubGlobal('cancelAnimationFrame', () => {}) })
afterEach(() => {
  vi.unstubAllGlobals()
  settings.mirror('general.language', DEFAULTS['general.language'])
})

it('Q04–06 число голосов относится к конкретному треку, отзыв скрывает правку у гостя', () => {
  const room = fixture()
  const host = page(room, 'mira')
  expect(host).toContain('Правка очереди для guest')
  expect(host).toContain('Всего голосов 0')
  expect(host).toContain('Всего голосов 1')
  expect(host.match(/Не могу слушать/g)).toHaveLength(2)
  expect(host).toContain('Поставить следующим')
  const editor = page(room, 'guest')
  expect(editor).toContain('Поставить следующим')
  expect(editor).toContain('Добавить, что играет у меня')
  expect(editor).not.toContain('Очистить очередь')
  expect(editor).toContain('Скорость меняет хост или диджей')
  room.members[1].queue_editor = false
  const listener = page(room, 'guest')
  expect(listener).not.toContain('Поставить следующим')
  expect(listener).not.toContain('aria-label="Убрать"')
  expect(listener).toContain('Предложить, что играет у меня')
  expect(listener).toContain('Всего голосов 1')
})

it('на прежнем сервере не видно неподдерживаемых действий', () => {
  const room = fixture()
  room.members = room.members.map(({ username, display_name, avatar_url }) => ({ username, display_name, avatar_url }))
  const legacy = page(room, 'mira')
  expect(legacy).not.toContain('Правка очереди')
  expect(legacy).not.toContain('Готов слушать')
  expect(legacy).not.toContain('Всего голосов')
  expect(legacy).toContain('Отдать пульт')
})

it('пять переводов включают действия гостя и объяснение для группы', () => {
  for (const locale of ['en', 'uk', 'de', 'es', 'pl'] as const) {
    settings.mirror('general.language', locale)
    const body = page(fixture(), 'mira')
    for (const text of ['Готов слушать', 'Правка очереди', 'Твой ответ видят', 'Всего голосов', 'Поставить следующим', '{track}', '{count}']) {
      expect(body).not.toContain(text)
    }
  }
})

it('переданный пульт можно вернуть хосту, не выдавая лидеру управление ролями', () => {
  const room = fixture()
  room.leader = 'guest'
  const guest = page(room, 'guest')
  expect(guest).toContain('Вернуть пульт хосту')
  expect(guest).not.toContain('Отдать пульт')
  expect(guest).not.toContain('Правка очереди для')
  const host = page(room, 'mira')
  expect(host).toContain('Забрать пульт')
  expect(host).toContain('aria-label="Скорость"')
  room.leader = 'mira'
  expect(page(room, 'guest')).not.toContain('Вернуть пульт хосту')
})


it('хост сохраняет скорость и сведение при передаче пульта; голосование не выдаёт право сведения', () => {
  const room = fixture()
  room.leader = 'guest'
  // Legacy queue-choice fields do not disable a separately advertised blend protocol.
  room.members = room.members.map(({ username, display_name, avatar_url }) => ({ username, display_name, avatar_url }))
  roomLive.blendProtocol = true
  try {
    const host = page(room, 'mira')
    expect(host).toContain('aria-label="Скорость"')
    expect(host).toContain('Подготовить сведение на 6 с')
    expect(host).toMatch(/<button[^>]*disabled[^>]*>Подготовить сведение на 6 с<\/button>/)
    expect(host).not.toContain('Готов слушать')
    room.djs = ['guest']
    const dj = page(room, 'guest')
    expect(dj).toContain('aria-label="Скорость"')
    expect(dj).not.toContain('Подготовить сведение на 6 с')
    roomLive.blendProtocol = false
    expect(page(room, 'mira')).not.toContain('Подготовить сведение на 6 с')
  } finally { roomLive.blendProtocol = false }
})


it('действия возврата пульта переведены во всех языках', () => {
  const room = fixture()
  room.leader = 'guest'
  for (const locale of ['en', 'uk', 'de', 'es', 'pl'] as const) {
    settings.mirror('general.language', locale)
    expect(page(room, 'mira')).not.toContain('Забрать пульт')
    expect(page(room, 'guest')).not.toContain('Вернуть пульт хосту')
  }
})

it('хост видит читаемое предложение, не сырые ID, а гость не видит его совсем', () => {
  const room = fixture()
  const known = 'yt:fixture_001', unknown = 'yt:fixture_002'
  const refs = [known, unknown]
  const tracks = new Map<string, Track>([[known, { ref: known, title: 'Synthetic proposal title' } as Track]])
  const old = roomLive.proposals
  roomLive.proposals = [{ id: '0123456789abcdef0123456789abcdef', by: 'guest', count: refs.length, refs }]
  try {
    const host = page(room, 'mira', tracks)
    expect(host).toContain('Synthetic proposal title')
    expect(host).toContain('Неизвестный трек')
    expect(host).toContain('YouTube Music')
    expect(host).not.toContain(known)
    expect(host).not.toContain(unknown)
    const guest = page(room, 'guest', tracks)
    expect(guest).not.toContain('Synthetic proposal title')
    expect(guest).not.toContain(unknown)
  } finally { roomLive.proposals = old }
})
