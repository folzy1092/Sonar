import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { api, type Track } from '../lib/api'
import { telemetry } from '../lib/telemetry.svelte'
import { privateSession } from '../lib/private-session.svelte'
import { accountScopeChanged } from '../lib/library-scope'
import { remote } from '../lib/remote.svelte'
import { settings } from '../lib/settings.svelte'
import { player } from './player.svelte'

const track: Track = { ref:'sc:12', title:'Record', artist:'Singer', duration_ms:60_000,
  artists:[], album:null, cover_url:null, url:null, explicit:false, available:true }
const scope = 'v2-0000000000000007'
beforeEach(() => {
  privateSession.set(false)
  settings.replaceProfileOverrides({ values: [], scopeToken:scope })
  Object.assign(player,{ tracks:[track, {...track,ref:'sc:13'}], order:[0,1], entryIds:[12,13], pos:0, snapScope:scope,
    hiddenQueue:false, privacyEntry:undefined, snapAccount:'a', context:'favorites', contextTitle:'Collection', startedAt:1, listenedMs:56_000,
    playing:true, positionMs:56_000, durationMs:60_000, playPrivacy:privateSession.mark() })
  vi.spyOn(api,'savePlayerState').mockResolvedValue(undefined)
  vi.spyOn(api,'recordPlay').mockResolvedValue(undefined)
  vi.spyOn(api,'recentKeep').mockResolvedValue(undefined)
})
afterEach(() => { privateSession.set(false); vi.restoreAllMocks() })

it('в приватном сеансе трек и очередь не уходят на пульт, в историю и снимок', async () => {
  expect(remote['snapshot']().track?.ref).toBe('sc:12')
  expect(player['snapshotBody']('a',5)).not.toBeNull()
  privateSession.set(true)
  player['saveState']()
  player['keepRecent']('sc:12')
  const duration = vi.fn()
  const stop = player.onPlayedDuration(duration)
  try { player['finishPlay']() } finally { stop() }
  expect(duration).toHaveBeenCalledWith(56_000)
  expect(telemetry.collecting).toBe(false)
  expect(telemetry.mixGeneration).toBeNull()
  expect(api.savePlayerState).not.toHaveBeenCalled()
  expect(api.recordPlay).not.toHaveBeenCalled()
  expect(api.recentKeep).not.toHaveBeenCalled()
  expect(player['snapshotBody']('a',6)).toBeNull()
  expect(remote['snapshot']()).toMatchObject({track:null,playing:false,queue:[],context_title:null,duration_ms:0,position_ms:0})
  const command = vi.spyOn(player,'command').mockResolvedValue(undefined)
  await remote.run({type:'next'})
  expect(command).not.toHaveBeenCalled()
})

it('после выключения прежние секунды не становятся прослушиванием, новый запуск учитывается', () => {
  const observer = vi.fn()
  const detach = player.onTrackEnd(observer)
  try {
    privateSession.set(true)
    privateSession.set(false)
    player['saveState']()
    expect(api.savePlayerState).not.toHaveBeenCalled()
    expect(player['snapshotBody']('a',7)).toBeNull()
    player['finishPlay']()
    expect(observer).not.toHaveBeenCalled()
    expect(api.recordPlay).not.toHaveBeenCalled()
    Object.assign(player,{ startedAt:2, listenedMs:56_000, playPrivacy:privateSession.mark() })
    player['finishPlay']()
    expect(api.recordPlay).toHaveBeenCalledOnce()
    expect(observer).toHaveBeenCalledOnce()
  } finally { detach() }
})

it('фоновая сверка сохраняет выбор, смена владельца завершает режим', () => {
  const before = privateSession.mark()
  privateSession.set(true)
  const inside = privateSession.mark()
  accountScopeChanged(false)
  expect(privateSession.active).toBe(true)
  accountScopeChanged(true)
  expect(privateSession.active).toBe(false)
  expect(privateSession.publicSince(before)).toBe(false)
  expect(privateSession.publicSince(inside)).toBe(false)
})

it('уже запрошенная песня пульта не запустится после входа и выхода из режима', async () => {
  let release!: (rows: Track[]) => void
  const lookup = new Promise<Track[]>(r => { release = r })
  vi.spyOn(api,'cachedTracks').mockReturnValue(lookup)
  const play = vi.spyOn(player,'playList').mockResolvedValue(undefined)
  const pending = remote.run({type:'play',wave:false,ref:'sc:42'})
  privateSession.set(true)
  privateSession.set(false)
  release([{...track,ref:'sc:42'}])
  await pending
  expect(play).not.toHaveBeenCalled()
})

it('R02 · выключение режима само не публикует прежнюю очередь и текущий трек', () => {
  const notify = vi.spyOn(api,'mediaUpdate').mockResolvedValue(undefined)
  privateSession.set(true)
  privateSession.set(false)
  player['updateMedia']()
  expect(notify.mock.calls.at(-1)?.[1]).toBe(true)
  expect(remote['snapshot']()).toMatchObject({track:null,queue:[],context_title:null})
})

it('T07 · потеря выхода отменяет ожидающий разрешения переход при уже остановленных деках', async () => {
  const graph = Object.assign(new EventTarget(), { sinkId:'phones' })
  player.output.attach(graph)
  const position = player.pos
  const load = vi.spyOn(player as any,'load').mockResolvedValue(undefined)
  Object.assign(player, {playing:false, loading:false, accessPending:Promise.resolve(true)})
  try {
    const pending = player.next(false)
    graph.sinkId = ''
    graph.dispatchEvent(new Event('sinkchange'))
    await pending
    expect(player.pos).toBe(position)
    expect(load).not.toHaveBeenCalled()
  } finally {
    player.output.detach()
    Object.assign(player, {accessPending:null})
  }
})

it('R02 · поздняя загрузка и повторный запрос той же строки не снимают приватность, следующая строка публична', () => {
  privateSession.set(true)
  const pending = privateSession.mark()
  privateSession.set(false)
  player['bindPrivacy'](pending)
  expect(player.privatePlayback).toBe(true)
  player['bindPrivacy'](privateSession.mark())
  expect(player.privatePlayback).toBe(true)
  player.pos = 1
  player['bindPrivacy'](privateSession.mark())
  expect(player.privatePlayback).toBe(false)
})

it('R02 · возврат из временной очереди не открывает прежний трек или соседей', async () => {
  privateSession.set(true)
  const previous = player.snapshotQueue()!
  privateSession.set(false)
  Object.assign(player,{ entryIds:[20,21], pos:0 })
  player['bindPrivacy'](privateSession.mark())
  expect(player.privatePlayback).toBe(false)
  vi.spyOn(player as any,'load').mockResolvedValue(undefined)
  await player.restoreQueue(previous, false)
  expect(player.privatePlayback).toBe(true)
  expect(remote['snapshot']()).toMatchObject({ track:null, queue:[], context_title:null })
  expect(player['snapshotBody']('a',8)).toBeNull()
  player.pos = 1
  player['bindPrivacy'](privateSession.mark())
  expect(player.privatePlayback).toBe(false)
  expect(remote['snapshot']()).toMatchObject({ track:{ref:'sc:13'}, queue:[], context_title:null })
  player['saveState']()
  expect(api.savePlayerState).not.toHaveBeenCalled()
})

it('TRIAL19. Поля истории у принятой деки остаются целыми миллисекундами', () => {
  Object.assign(player, {pos:1, context:'search', startedAt:1_798_349_543_089 + 1/3, listenedMs:31_158.75})
  player['finishPlay']()
  player['finishPlay']()
  expect(api.recordPlay).toHaveBeenCalledOnce()
  expect(api.recordPlay).toHaveBeenCalledWith({
    ref:'sc:13', artist:track.artist, context:'search', played_at:1_798_349_543_089, listened_ms:31_159,
  },'a',scope)
})
