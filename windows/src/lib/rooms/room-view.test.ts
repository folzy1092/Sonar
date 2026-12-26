import { render } from 'svelte/server'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import RoomView from '../../pages/social/RoomView.svelte'
import { DEFAULTS, settings } from '../settings.svelte'
import { newRoom, type Room } from './room-core'

function fixture() {
  const host = { username: 'mira', display_name: null, avatar_url: null }
  const room = newRoom('r1', host, ['sc:1', 'sc:2', 'sc:2'], 1000)
  room.members.push({ ...host, username: 'guest', queue_editor: true, vote_entry: 'q2', next_ready: false })
  return room
}

function page(room: Room, viewer: string) {
  const noop = () => {}
  return render(RoomView, { props: {
    room, viewer, title: 'Комната', capacity: 4, names: new Map(), byRef: new Map(),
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
