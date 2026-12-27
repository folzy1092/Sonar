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
    snapAccount:'a', context:'favorites', contextTitle:'Collection', startedAt:1, listenedMs:56_000,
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
