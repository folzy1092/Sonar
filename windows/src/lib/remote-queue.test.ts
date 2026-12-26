import { beforeEach, expect, it, vi } from 'vitest'
import { remote } from './remote.svelte'
import type { RemoteState } from './remote-core'

const fixture = vi.hoisted(() => ({
  player: {
    pos: 0, order: [0, 1, 2, 3], entryIds: [10, 20, 30, 40],
    upNext: [{ ref: 'sc:a' }, { ref: 'sc:b' }, { ref: 'sc:a' }],
    jumpTo: vi.fn(),
  },
  send: vi.fn(async () => {}),
}))
vi.mock('../player/player.svelte', () => ({ player: fixture.player }))
vi.mock('./api', () => ({ api: { remoteState: fixture.send } }))
vi.mock('./settings.svelte', () => ({ settings: { get: () => true } }))
vi.mock('./library.svelte', () => ({ library: {} }))
vi.mock('./my-subscription.svelte', () => ({ mySubscription: () => null }))
vi.mock('../player/my-wave.svelte', () => ({ wave: {} }))
vi.mock('./toast.svelte', () => ({ toast: {} }))
vi.mock('./i18n.svelte', () => ({ t: (text: string) => text }))

const state = remote as unknown as { sent: RemoteState | null; sentEntries: readonly number[]; push(next: RemoteState): void }
const { player } = fixture
function publish() {
  state.push({ queue: player.upNext.slice(), position_at: 1000 } as RemoteState)
}
beforeEach(() => {
  state.sent = null
  player.order = [0, 1, 2, 3]
  player.upNext = [{ ref: 'sc:a' }, { ref: 'sc:b' }, { ref: 'sc:a' }]
  vi.clearAllMocks()
  publish()
})

it('пульт выбирает второе вхождение после перемешивания одинаковых записей', async () => {
  player.order = [0, 3, 2, 1]
  await remote.run({ type: 'queue_play_index', index: 2 })
  expect(player.jumpTo).toHaveBeenCalledExactlyOnceWith(0)
})

it('пульт не играет первый дубль вместо удалённого второго', async () => {
  player.order.pop()
  player.upNext.pop()
  await remote.run({ type: 'queue_play_index', index: 2 })
  expect(player.jumpTo).not.toHaveBeenCalled()
})

it('команда к старой очереди не запускает её новую копию с теми же ref', async () => {
  const old = player.entryIds
  player.entryIds = [50, 60, 70, 80]
  try {
    await remote.run({ type: 'queue_play_index', index: 2 })
    expect(player.jumpTo).not.toHaveBeenCalled()
  } finally { player.entryIds = old }
})

it('задержавшаяся команда использует снимок на момент поступления, а не новую рассылку', async () => {
  const original = state.sentEntries
  player.order = [0, 3, 1, 2]
  player.upNext = [{ ref: 'sc:a' }, { ref: 'sc:a' }, { ref: 'sc:b' }]
  publish()
  await remote.run({ type: 'queue_play_index', index: 2 }, original)
  expect(player.jumpTo).toHaveBeenCalledExactlyOnceWith(0)
  state.sent = null
  await remote.run({ type: 'queue_play_index', index: 2 }, original)
  expect(player.jumpTo).toHaveBeenCalledTimes(1)
})
