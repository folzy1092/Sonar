import { beforeEach, expect, it, vi } from 'vitest'
import type { Track } from '../api'
import { invalidateImportScope } from '../import-scope'
import { privateSession } from '../private-session.svelte'
import { newRoom } from './room-core'
import { roomSelection } from './room-selection.svelte'

const h = vi.hoisted(() => ({
  account: { signedIn: true, checked: true, reachable: true, user: { username: 'me' }, sessionGeneration: 1 },
  visibility: { 'privacy.room_visible': 'friends', 'privacy.now_playing': 'everyone' },
  cachedTracks: vi.fn(),
  save: vi.fn(),
  stamp: 'active', failed: false,
}))
vi.mock('../account.svelte', () => ({ account: h.account }))
vi.mock('../settings.svelte', () => ({ settings: {
  loaded: true, get loadFailed() { return h.failed }, verifiedProfileStamp: () => h.stamp, get: (key: keyof typeof h.visibility) => h.visibility[key],
} }))
vi.mock('../offline.svelte', () => ({ offline: { on: false } }))
vi.mock('../api', () => ({ api: { cachedTracks: h.cachedTracks } }))

function track(ref: string): Track {
  return { ref, title: 'Трек ' + ref, artist: 'Автор', artists: [], album: null, explicit: false, duration_ms: 40000,
    cover_url: null, url: null, available: true }
}

function leave(count = 2) {
  const rows = Array.from({ length: count }, (_, i) => track('sc:' + (i + 1)))
  const room = newRoom('one', { username: 'me', display_name: null, avatar_url: null }, rows.map(r => r.ref), 10)
  roomSelection.enter(room.id)
  roomSelection.finish(room, { ...room, closed: true, rev: 2 }, new Map(rows.map(t => [t.ref, t])), true)
  return roomSelection.current!
}

beforeEach(() => {
  roomSelection.clear()
  h.account.sessionGeneration = 1
  h.account.checked = h.account.reachable = true
  privateSession.set(false)
  h.visibility['privacy.room_visible'] = 'friends'
  h.visibility['privacy.now_playing'] = 'everyone'
  h.stamp = 'active'
  h.failed = false
  h.save.mockReset().mockResolvedValue({ id: 'local' })
  h.cachedTracks.mockReset().mockImplementation(async (refs: string[]) => refs.map(track))
})

it('одна запись в новый плейлист в исходном порядке после проверки порциями', async () => {
  const shown = leave(237)
  await Promise.all([roomSelection.save(shown, 'Треки', h.save), roomSelection.save(shown, 'Треки', h.save)])
  expect(h.cachedTracks.mock.calls.map(([rows]) => rows.length)).toEqual([100, 100, 37])
  expect(h.save).toHaveBeenCalledExactlyOnceWith({
    name: 'Треки', tracks: shown.tracks.map(t => track(t.ref)), scopeToken: 'active',
  })
  expect(roomSelection.current).toBeNull()
})

it('пропавший трек требует нового подтверждения и прежняя кнопка не работает', async () => {
  const shown = leave()
  h.cachedTracks.mockResolvedValueOnce([{ ...track('sc:1'), available: false }, track('sc:2')])
  await roomSelection.save(shown, 'Треки', h.save)
  expect(roomSelection.current?.changed).toBe(true)
  expect(roomSelection.current?.tracks.map(t => t.ref)).toEqual(['sc:2'])
  await roomSelection.save(shown, 'Треки', h.save)
  expect(h.save).not.toHaveBeenCalled()
  await roomSelection.save(roomSelection.current!, 'Треки', h.save)
  expect(h.save).toHaveBeenCalledExactlyOnceWith({ name: 'Треки', tracks: [track('sc:2')], scopeToken: 'active' })
})

it.each(['private', 'returned', 'hidden', 'now', 'session', 'account', 'epoch', 'unknown', 'offline', 'join', 'load failure'])(
  'смена доступа до завершения сверки блокирует запись · %s', async reason => {
    const shown = leave()
    let resolve!: (tracks: Track[]) => void
    h.cachedTracks.mockImplementationOnce(() => new Promise<Track[]>(done => { resolve = done }))
    const result = roomSelection.save(shown, 'Треки', h.save)
    if (reason === 'private' || reason === 'returned') privateSession.set(true)
    if (reason === 'returned') privateSession.set(false)
    if (reason === 'hidden') h.visibility['privacy.room_visible'] = 'nobody'
    if (reason === 'now') h.visibility['privacy.now_playing'] = 'nobody'
    if (reason === 'session') h.account.sessionGeneration += 2
    if (reason === 'account') h.stamp = 'new'
    if (reason === 'epoch') invalidateImportScope()
    if (reason === 'load failure') h.failed = true
    if (reason === 'unknown') h.account.checked = false
    if (reason === 'offline') h.account.reachable = false
    if (reason === 'join') roomSelection.enter('next')
    resolve(shown.tracks.map(t => track(t.ref)))
    await result
    expect(h.save).not.toHaveBeenCalled()
    expect(roomSelection.current).toBeNull()
    expect(roomSelection.saving).toBe(false)
  },
)

it('повтор после отказа возможен только для всё ещё открытой карточки', async () => {
  const shown = leave()
  h.save.mockResolvedValueOnce(null)
  await roomSelection.save(shown, 'Треки', h.save)
  expect(roomSelection.current).toBe(shown)
  roomSelection.dismiss(shown)
  await roomSelection.save(shown, 'Треки', h.save)
  expect(h.save).toHaveBeenCalledTimes(1)
})
