import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { bookmarkLabel, momentAction, TrackBookmarks, workOf } from './track-bookmarks'

const rec={ref:'sc:1',duration:121000}
const work=workOf('Поля','Север')
const other={ref:'ym:1',duration:119000}
let storage:Map<string,string>
beforeEach(()=>{
  storage=new Map()
  vi.stubGlobal('localStorage',{getItem:(k:string)=>storage.get(k)??null,setItem:(k:string,v:string)=>storage.set(k,v)})
})
afterEach(()=>{vi.unstubAllGlobals()})

it('I08 · подпись и момент видит только владелец после повторного открытия',()=>{
  const current=new TrackBookmarks('A')
  const deck={...rec,url:'https://example.invalid',art:'private.webp'}
  expect(current.add(deck,work,63000,'  Припев  ')).toBe(true)
  expect([...storage.values()].join()).not.toMatch(/example|private/)
  expect(new TrackBookmarks('B').rows).toHaveLength(0)
  expect(new TrackBookmarks('').add(rec,work,61000,'')).toBe(false)
  const back=new TrackBookmarks('A')
  expect(back.rows[0]).toMatchObject({at:63000,label:'Припев'})
  expect(back.remove(back.rows[0])).toBe(true)
  expect(new TrackBookmarks('A').rows).toHaveLength(0)
})

it('I08 · другой источник и изменившаяся длительность требуют привязки, оригинал сохранён',()=>{
  const current=new TrackBookmarks('A')
  current.add(rec,work,63000,'Припев')
  const first=current.rows[0]
  expect(momentAction(first,rec,work)).toBe('seek')
  expect(momentAction(first,{...rec,duration:120999},work)).toBe('ask')
  expect(momentAction(first,{...other,duration:rec.duration},work)).toBe('ask')
  expect(momentAction(first,other,workOf('  поля ','СЕВЕР'))).toBe('ask')
  expect(momentAction(first,other,workOf('Поля 2','Север'))).toBe('hidden')
  expect(momentAction(first,{...other,duration:63000},work)).toBe('outside')
  expect(current.bind(first,{...other,duration:63000},work)).toBe(false)
  expect(current.bind(first,other,work)).toBe(true)
  const bound=new TrackBookmarks('A').rows[0]
  expect(momentAction(bound,rec,work)).toBe('seek')
  expect(momentAction(bound,other,work)).toBe('seek')
  expect(momentAction(bound,{...other,duration:other.duration+1},work)).toBe('ask')
})

it('I08 · отказывает при устаревшем снимке и ошибке хранилища',()=>{
  const a=new TrackBookmarks('A'), b=new TrackBookmarks('A')
  expect(a.add(rec,work,-1,'')).toBe(false)
  expect(a.add(rec,work,rec.duration,'')).toBe(false)
  expect(b.add(rec,work,42000,'До')).toBe(true)
  expect(a.add(rec,work,43000,'После')).toBe(false)
  expect(bookmarkLabel('Я'.repeat(100))).toHaveLength(80)
  vi.stubGlobal('localStorage',{getItem:()=>null,setItem:()=>{throw Error()}})
  const failed=new TrackBookmarks('A')
  expect(failed.add(rec,work,1,'Подпись')).toBe(false)
  expect(failed.rows).toEqual([])
})
