import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { api, type Track } from '../lib/api'
import { account } from '../lib/account.svelte'
import type { Room } from '../lib/rooms/room-core'
import { RoomPlayback } from '../lib/rooms/room-playback.svelte'
import { player } from './player.svelte'

const tr = (ref: string): Track => ({ ref, title: ref, artist: 'A', artists: [], album: null, duration_ms: 60_000,
  cover_url: null, url: null, explicit: false, available: true })
const room = (over: Partial<Room> = {}): Room => ({
  id: 'winter', host: 'alice', leader: 'alice', members: [], djs: [], closed: false, rev: 1, pos: 0,
  queue: ['q0', 'q1'].map(entry_id => ({ entry_id, ref: 'sc:10', added_by: 'alice' })),
  playing: false, anchor: { server_ts_ms: 1000, position_ms: 31000 }, ...over,
})
const resolve = vi.fn(async (ref: string): Promise<Track | null> => tr(ref))
const flush = () => new Promise(r => setTimeout(r, 0))
const load = vi.fn(async (autoplay: boolean, ms = 0) => {
  player.positionMs = ms
  player.durationMs = 60000
  player.playing = autoplay
})
let follower: RoomPlayback

beforeEach(() => {
  resolve.mockClear()
  load.mockClear()
  player['audio'] = { pause: vi.fn(), currentTime: 0, paused: true } as unknown as HTMLAudioElement
  Object.assign(player, {
    tracks: [tr('sc:1'), tr('sc:2'), tr('sc:1')], order: [1, 2, 0], entryIds: [12, 13, 14],
    pos: 1, positionMs: 18567, durationMs: 60000, context: 'favorites', contextTitle: 'Своё',
    shuffle: true, repeat: 'all', playing: false, error: null,
  })
  vi.spyOn(player as unknown as {load: typeof load}, 'load').mockImplementation(load)
  vi.spyOn(player as unknown as {updateMedia():void}, 'updateMedia').mockImplementation(() => {})
  vi.spyOn(api, 'cacheTracks').mockResolvedValue(undefined)
  vi.spyOn(api, 'savePlayerState').mockResolvedValue(undefined)
  vi.spyOn(api, 'setSetting').mockResolvedValue(undefined)
  follower = new RoomPlayback({ resolve, serverNow: () => 1000 })
})
afterEach(() => {
  follower.stop()
  player['audio'] = null
  vi.restoreAllMocks()
})

it('не запускает паузу даже на мгновение, снимок и выход возвращают своё вхождение', async () => {
  const initial = player.snapshotQueue()
  follower.follow(room())
  await flush()
  expect(load.mock.calls.map(([play]) => play)).toEqual([false])
  expect(player.current?.ref).toBe('sc:10')
  expect(player.positionMs).toBe(31000)
  expect(player['snapshotBody']('alice', 2)?.context).toBe('favorites')
  player.shuffle = false
  player.repeat = 'off'
  follower.stop()
  await flush()
  expect(player.snapshotQueue()).toEqual(initial)
  expect([player.playing, player.shuffle, player.repeat]).toEqual([false, true, 'all'])
  expect(load.mock.calls.at(-1)?.slice(0, 2)).toEqual([false, 18567])
  expect(vi.mocked(api.savePlayerState).mock.calls.some(([state]) => state.context === 'room:winter')).toBe(false)
})

it('очистка отменяет загрузку и подготовленные деки, не теряя свою очередь при закрытии', async () => {
  const initial = player.snapshotQueue()
  follower.follow(room())
  await flush()
  const token = player['loadToken']
  const abort = vi.spyOn(player['blend'], 'abort')
  follower.follow(room({ queue: [], rev: 2 }))
  await flush()
  expect(abort).toHaveBeenCalled()
  expect(player['loadToken']).toBeGreaterThan(token)
  expect(player.current).toBeFalsy()
  expect(player.context).toBe('room:winter')
  follower.follow(room({ closed: true, rev: 3 }))
  await flush()
  expect(player.snapshotQueue()).toEqual(initial)
  expect(player.playing).toBe(false)
})

it('дубль после пропавшего трека загружается, перемещение того же вхождения не перезагружает', async () => {
  resolve.mockResolvedValueOnce(null)
  follower.follow(room())
  await flush()
  follower.follow(room({ pos: 1, rev: 2 }))
  await flush()
  expect(resolve).toHaveBeenCalledTimes(2)
  expect(player.current?.ref).toBe('sc:10')
  follower.follow(room({ queue: room().queue.slice(1), pos: 0, rev: 3 }))
  await flush()
  expect(load).toHaveBeenCalledTimes(1)
})

it('старый поиск не блокирует новое вхождение с тем же ref', async () => {
  let release!: (value: Track) => void
  resolve.mockImplementationOnce(() => new Promise(r => { release = r }))
  follower.follow(room())
  follower.follow(room({ pos: 1, rev: 2 }))
  await flush()
  const started = player.current?.ref
  release(tr('sc:10'))
  await flush()
  expect(started).toBe('sc:10')
  expect(load).toHaveBeenCalledTimes(1)
})

it.each(['личная очередь', 'повторный вход'])('отзывает поздний поиск и следующий тик — %s', async change => {
  let release!: (value: Track) => void
  resolve.mockImplementationOnce(() => new Promise(r => { release = r }))
  follower.follow(room())
  if (change === 'личная очередь') await player.playList([tr('sc:98')], 0, 'search')
  else account.sessionGeneration += 2
  const chosen = player.snapshotQueue()
  release(tr('sc:10'))
  await flush()
  follower.follow(room({ rev: 2 }))
  await flush()
  follower.stop()
  expect(player.snapshotQueue()).toEqual(chosen)
})

it('выход после личного запуска не откатывает новый выбор', async () => {
  follower.follow(room())
  await flush()
  await player.playList([tr('sc:98')], 0, 'search')
  follower.follow(room({ rev: 2 }))
  await flush()
  follower.stop()
  expect(player.context).toBe('search')
  expect(player.current?.ref).toBe('sc:98')
})
