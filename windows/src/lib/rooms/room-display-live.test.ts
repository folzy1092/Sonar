import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { RoomTrackDisplay, Track } from '../api'
import { privateSession } from '../private-session.svelte'

const A = 'yt:fixture_001', B = 'yt:fixture_002', C = 'yt:fixture_003', FOREIGN = 'yt:fixture_004'
const h = vi.hoisted(() => ({
  handlers: {} as Record<string, (e: {payload: unknown}) => void>,
  invoke: vi.fn(), cached: vi.fn(), fill: vi.fn(), display: vi.fn(), follow: vi.fn(), stop: vi.fn(),
  session: { signedIn: true, checked: true, reachable: true, sessionGeneration: 0, user: { username: 'me' } },
  offline: { on: false },
}))
vi.mock('@tauri-apps/api/event', () => ({listen: async (name: string, cb: (e: {payload: unknown})=>void) => {
  h.handlers[name]=cb; return () => {}
}}))
vi.mock('@tauri-apps/api/core', () => ({invoke: (...a: unknown[])=>h.invoke(...a)}))
vi.mock('../tauri', () => ({isTauri:true}))
vi.mock('../account.svelte', () => ({account:h.session}))
vi.mock('../settings.svelte', () => ({settings:{loaded:true,loadFailed:false,get:()=> 'friends',verifiedProfileStamp:()=> 'scope-a'}}))
vi.mock('../offline.svelte', () => ({offline:h.offline}))
vi.mock('../toast.svelte', () => ({toast:{show:vi.fn(),dismissPeer:vi.fn()}}))
vi.mock('../i18n.svelte', () => ({t:(s:string)=>s}))
vi.mock('../api', () => ({api:{
  cachedTracks: (refs:string[])=>h.cached(refs), fillTracks: (refs:string[])=>h.fill(refs),
  roomTrackDisplay: (refs:string[])=>h.display(refs),
}}))
vi.mock('../../app/router.svelte', () => ({router:{finishRoom:vi.fn(),go:vi.fn()}}))
vi.mock('./room-playback.svelte', () => ({RoomPlayback:class{
  get intentVersion(){return 0}
  // The display-only fixture enters without a personal playback queue.
  personalBatch(){return null}
  follow=h.follow
  stop=h.stop
  resyncNow=vi.fn()
}}))
import { roomLive } from './room-live.svelte'
import type { Room } from './room-core'

const row = (ref: string): RoomTrackDisplay => ({ref,title:'Public metadata',artist:'Fixture',duration_ms:120000,cover_url:null})
const cached = (ref: string): Track => ({ref,title:'Cached card',artist:'Fixture',duration_ms:100000,cover_url:null,
  url:null,album:null,artists:[],explicit:false,available:false})
const room = (id='r1'): Room => ({
  id,host:'me',leader:'me',djs:[],members:[{username:'me',display_name:'Me',avatar_url:null}],
  queue:[A,B,C].map(ref=>({ref,added_by:'me'})),pos:0,playing:false,
  anchor:{server_ts_ms:1000,position_ms:0},rev:1,closed:false,
})
const live=(snapshot:Room)=>h.handlers['live-event']({payload:{type:'room.state',room:snapshot}})
const flush=()=>new Promise(resolve=>setTimeout(resolve,0))

beforeEach(async()=>{
  h.invoke.mockReset().mockImplementation(async (cmd:string,args:{path?:string})=>{
    if(cmd==='room_api' && args.path==='config') return {room_limit:{free:4,deep:8}}
    if(cmd==='room_api') return {rooms:[],invites:[]}
    return undefined
  })
  h.cached.mockReset().mockImplementation(async (refs:string[])=>refs.includes(B)?[cached(B)]:[])
  h.fill.mockReset().mockResolvedValue({tracks:[],failed:[]})
  h.display.mockReset().mockImplementation(async (refs:string[])=>refs.map(row))
  h.session.signedIn=h.session.reachable=h.session.checked=true
  h.offline.on=false
  privateSession.set(false)
  await roomLive.listenGlobal()
  roomLive.leave()
  live({...room(),members:[],closed:true})
})
afterEach(()=>roomLive.leave())

it('only uncached current/next and explicitly visible room rows request display metadata, not playback', async()=>{
  await roomLive.accept('r1')
  live(room())
  await flush()
  expect(roomLive.personalBatch).toBeNull()
  expect(h.display).toHaveBeenCalledTimes(1)
  expect(h.display).toHaveBeenCalledWith([A])
  expect(roomLive.displayTracks.get(A)?.title).toBe('Public metadata')
  expect(roomLive.tracks.has(A)).toBe(false)
  expect(await roomLive.track(A)).toBeNull()
  expect(roomLive.tracks.get(B)?.title).toBe('Cached card')
  expect(h.display).toHaveBeenCalledTimes(1)
  roomLive.requestDisplay([A,C,FOREIGN,'yt:bad'])
  await flush()
  expect(h.display).toHaveBeenCalledTimes(2)
  expect(h.display).toHaveBeenLastCalledWith([C])
  expect(roomLive.displayTracks.has(FOREIGN)).toBe(false)
  expect(roomLive.tracks.has(C)).toBe(false)
  live({...room(),rev:2,queue:room().queue.filter(q=>q.ref!==C)})
  expect(roomLive.displayTracks.has(C)).toBe(false)
})

it('late response after room exit cannot insert metadata or affect playback', async()=>{
  await roomLive.accept('r1')
  live(room())
  await flush()
  let complete!: (rows:RoomTrackDisplay[])=>void
  h.display.mockImplementationOnce(()=>new Promise<RoomTrackDisplay[]>(r=>{complete=r}))
  roomLive.requestDisplay([C])
  await flush()
  expect(h.display).toHaveBeenLastCalledWith([C])
  roomLive.leave()
  complete([row(C),row(FOREIGN)])
  await flush()
  expect(roomLive.displayTracks.size).toBe(0)
  expect(roomLive.tracks.has(C)).toBe(false)
})

it('a canceled batch cannot strand the display worker when the same room becomes usable again', async()=>{
  await roomLive.accept('r1')
  live(room())
  await flush()
  let complete!: (rows:RoomTrackDisplay[])=>void
  h.display.mockImplementationOnce(()=>new Promise<RoomTrackDisplay[]>(r=>{complete=r}))
  roomLive.requestDisplay([C])
  await flush()
  h.offline.on=true
  complete([row(C)])
  await flush()
  expect(roomLive.displayTracks.has(C)).toBe(false)
  h.offline.on=false
  roomLive.requestDisplay([C])
  await flush()
  expect(h.display.mock.calls.filter(([refs])=>refs.includes(C))).toHaveLength(2)
  expect(roomLive.displayTracks.has(C)).toBe(true)
  expect(roomLive.tracks.has(C)).toBe(false)
})
