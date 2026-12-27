import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { Track } from '../../lib/api'
import { playlistRow, sourceOf } from '../playlist-queue'
import { pairTracks, SetMap, validPair } from './set-map.svelte'
import type { PreviewChoice } from './preview'

const track = {ref:'local:1', duration_ms:90000, title:'Дубль', artist:'A', available:true,
  url:'https://example.invalid/audio', cover_url:'file:///sample', explicit:false} as Track
const from = playlistRow(track,'pl_2','copy-1')
const to = playlistRow(track,'pl_2','copy-2')
const choice = {bpmA:120, bpmB:120, plan:{
  kind:'smooth', sync:false, bars:4, tempoA:120, tempoB:120, inAtBar:0, beatRatio:1, gainDb:0,
  inMs:7000, outMs:74000, endAMs:82000, ambientTrim:[1,.8,1], highTrimB:[0,-4,0],
}} as unknown as PreviewChoice
const done = {from,to,choice}
const data = new Map<string,string>()
beforeEach(() => {
  data.clear()
  vi.stubGlobal('localStorage',{getItem:(key:string)=>data.get(key), setItem:(k:string,v:string)=>data.set(k,v)})
})
afterEach(()=>vi.unstubAllGlobals())

it('G08 · только принятые точные пары с разными вхождениями, без автоматической записи', () => {
  const map = new SetMap()
  map.enter('a','1')
  map.accept(from,to,[11,12],null)
  map.accept(from,to,[11,12],{...done,to:{...to,ref:'local:2'}})
  map.accept(from,to,[11,11],done)
  map.finish()
  expect(map.open).toBe(false)
  map.accept(from,to,[11,12],done)
  map.accept(from,to,[12,13],done)
  expect(map.open).toBe(false)
  map.finish()
  expect(map.open).toBe(true)
  expect(map.played.map(x=>x.entries)).toEqual([[11,12],[12,13]])
  expect(data.size).toBe(0)
  expect(map.toggle(map.played[1])).toBe(true)
  expect([...data.values()].join('')).not.toMatch(/file:|https:|cover_url|audio/)
  const next = new SetMap()
  next.enter('a','2')
  expect(next.saved[0].choice).toEqual(choice)
  expect(pairTracks(next.saved[0]).map(t=>sourceOf(t)?.item)).toEqual(['copy-1','copy-2'])
  expect(next.toggle(next.saved[0])).toBe(true)
  expect(next.saved).toEqual([])
})

it('G08 · другой профиль и приватный сеанс не видят записей, очистка очереди не удаляет сохранённые пары', () => {
  const map = new SetMap()
  map.enter('a','1')
  map.accept(from,to,[1,2],done)
  const row = map.played[0]
  map.toggle(row)
  map.reset()
  expect(map.saved).toHaveLength(1)
  map.enter('b','1')
  expect(map.played).toHaveLength(0)
  expect(map.saved).toHaveLength(0)
  expect(map.toggle(row)).toBe(false)
  map.enter(null,'2')
  map.accept(from,to,[1,2],done)
  map.finish()
  expect(map.open).toBe(false)
  expect(map.saved).toHaveLength(0)
  map.enter('a','3')
  expect(map.saved[0]).toEqual(row)
})

it('G08 · повреждённая длина, недопустимый путь и усиление не попадают в дек', () => {
  const map = new SetMap()
  map.enter('a','1')
  map.accept(from,to,[1,2],done)
  const row = map.played[0]
  expect(validPair(row)).toBe(true)
  for (const delta of [{bars:Infinity},{tempoA:0},{inAtBar:5000},{highTrimA:[0,1]},{ambientTrim:[1,-1]}])
    expect(validPair({...row,choice:{...choice,plan:{...choice.plan,...delta}}})).toBe(false)
  expect(validPair({...row,tracks:[{...track,ref:'file:///private'},to]})).toBe(false)
  vi.stubGlobal('localStorage',{setItem:()=>{throw new Error('full')}})
  expect(map.toggle(row)).toBe(false)
  expect(map.saved).toHaveLength(0)
})
