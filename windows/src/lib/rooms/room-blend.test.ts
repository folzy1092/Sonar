import { expect, it, vi } from 'vitest'
import { RoomDecks, type RoomDeckPair } from '../../player/blend/room-decks'
import { blendFrame, matchesBlend, type RoomBlend } from './room-blend'
import { newRoom, type Room } from './room-core'

const plan: RoomBlend = {
  id: 'b9', version: 1, a: 'r2', b: 'r3', stage: 'armed',
  a_end_ms: 30000, a_out_ms: 24000, b_in_ms: 1100, b_end_ms: 30000, duration_ms: 6000, start_ms: 25000,
  rates: [1,1], ready: ['host'], gains: Array.from({length:33}, (_, i) =>
    [+Math.cos(Math.PI*i/64).toFixed(7), +Math.sin(Math.PI*i/64).toFixed(7)]),
}
const room: Room = {
  ...newRoom('r1', { username: 'host', display_name: null, avatar_url: null }, [], 1000),
  queue: [plan.a, plan.b].map(entry_id => ({ref: 'sc:1', added_by: 'host', entry_id})),
  playing: true, speed: 1, blend: plan,
}
it('R6 обе деки следуют общему времени, пауза гостя не изменяет план', () => {
  const at = (now: number, held = false) => blendFrame(room, now, 30000, 30000, held)
  expect(at(24999)?.runB).toBe(false)
  expect(at(28000)).toEqual({aMs:27000, bMs:4100, aGain:0.7071068, bGain:0.7071068, runB:true, finished:false})
  expect(at(28000, true)?.runB).toBe(false)
  expect(at(31100)).toMatchObject({finished:true,bMs:7200,aGain:0,bGain:1})
  expect(blendFrame({...room, playing:false, blend:{...plan,start_ms:null},
    anchor:{position_ms:27000,server_ts_ms:28000}},58000,30000,30000,false)).toMatchObject({bMs:4100,runB:false})
})
it('R6 разная версия, переставленный дубль и подмена кривой не дают запустить B', () => {
  expect(matchesBlend(room,30000,31000)).toBe(false)
  expect(matchesBlend({...room,queue:room.queue.slice().reverse()},30000,30000)).toBe(false)
  for (const patch of [{version:2},{start_ms:25001},{gains:[]},{gains:plan.gains.map((row,i)=>i===1?[2,0]:row)},
    {stage:'preparing'},{stage:'unavailable'},{duration_ms:0},{a:'r3'},{rates:[1,1.01]}]) {
    expect(blendFrame({...room,blend:{...plan,...patch} as RoomBlend},28000,30000,30000,false)).toBeNull()
  }
})

it('R6 при утрате B отзывает готовность даже без смены ревизии, после отмены не отвечает', async () => {
  const state: Room = {...room, blend:{...plan,stage:'preparing',ready:[],start_ms:null}}
  let now = 1000, valid = true
  const release = vi.fn(), answer = vi.fn()
  const deck = {el:{duration:30}}
  const pair = {a:deck,b:deck,valid:()=>valid,release} as unknown as RoomDeckPair
  const mix = new RoomDecks({now:()=>now,load:async()=>pair,answer})
  mix.update(state,false)
  await Promise.resolve()
  await Promise.resolve()
  expect(answer).toHaveBeenCalledWith(state,true)
  now += 3010
  mix.update(state,false)
  expect(answer).toHaveBeenCalledTimes(2)
  valid = false
  mix.update(state,false)
  expect(answer).toHaveBeenLastCalledWith(state,false)
  expect(release).toHaveBeenCalledTimes(1)
  mix.stop()
  mix.update(state,false)
  mix.stop()
  await Promise.resolve()
  await Promise.resolve()
  expect(answer).toHaveBeenCalledTimes(3)
  expect(release).toHaveBeenCalledTimes(2)
})
