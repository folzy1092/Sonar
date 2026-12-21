import { mount } from 'svelte'
import { mockIPC } from '@tauri-apps/api/mocks'
import { emit } from '@tauri-apps/api/event'
import '../../src/app.css'
import Host from './Host.svelte'
import { account } from '../../src/lib/account.svelte'
import { router } from '../../src/app/router.svelte'
import { settings } from '../../src/lib/settings.svelte'
import { roomLive } from '../../src/lib/rooms/room-live.svelte'

const room = {
  id: 'test', host: 'me', leader: 'me', djs: [],
  members: [{ username: 'me', display_name: 'Аня', avatar_url: null }],
  queue: [], pos: 0, playing: false, anchor: { server_ts_ms: 1000, position_ms: 0 }, rev: 1, closed: false,
}
let created = 0
let open = false
const sent: unknown[] = []
mockIPC(async (cmd, input) => {
  const { method, path, msg } = (input ?? {}) as { method: string; path: string; msg: unknown }
  if (cmd === 'room_api') {
    if (path === 'config') return { room_limit: { free: 5, deep: 9 } }
    if (method === 'POST') {
      created++
      open = true
      return room
    }
    return { rooms: open ? [room] : [], invites: [] }
  }
  if (cmd === 'live_send') { sent.push(msg); return null }
  if (cmd === 'live_connected') return true
  if (cmd === 'favorites') return []
  throw new Error('fixture')
}, { shouldMockEvents: true })

account.server = 'https://sonar-fixture.invalid'
account.signedIn = true
account.user = { id: 'me', username: 'me' } as typeof account.user
settings.set('general.language', 'ru')
await roomLive.listenGlobal()
router.go('community')
Object.assign(window, {
  fixture: {
    router, sent, get created() { return created },
    invite: () => emit('live-event', { type: 'room.invite', room_id: 'guest', from: 'mira' }),
    denied: () => emit('live-event', { type: 'room.error', room: 'guest', code: 'closed' }),
    joined: () => emit('live-event', { type: 'room.state', room: {
      ...room, id: 'guest', host: 'mira', leader: 'mira',
      members: [...room.members, { username: 'mira', display_name: 'Мира', avatar_url: null }],
    } }),
    left: () => emit('live-event', { type: 'room.error', room: 'guest', code: 'not_member' }),
    reject: () => emit('live-event', { type: 'room.error', room: room.id, code: 'forbidden' }),
    close: () => {
      open = false
      return emit('live-event', { type: 'room.state', room: { ...room, rev: 2, closed: true } })
    },
  },
})
mount(Host, { target: document.querySelector('#app')! })
