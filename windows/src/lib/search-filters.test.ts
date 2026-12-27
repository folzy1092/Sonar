import { expect, it } from 'vitest'
import type { Track } from './api'
import { defaults, hasFilters, invalidRange, matchesSearch, savedSearches, saveableQuery, searchOwner } from './search-filters'

const row = { ref:'sc:1', duration_ms:187000, album:{ref:'scalb:42',title:'Album'} } as Track
const cached = new Set([row.ref])
const albums = new Map([['scalb:42',{ year:null,released:'2024-06-01' }]])
const selected = {...defaults(),service:'sc' as const, offline:true, year:2024, fromSec:187,toSec:187,fromBpm:100,toBpm:120,key:0}
const facts = {bpm:120,key:0}

it('K07 · границы, до мажор и отсутствие анализа различаются', () => {
  expect(matchesSearch(row,selected,cached,albums,facts)).toBe(true)
  expect(matchesSearch(row,selected,cached,albums)).toBe(false)
  expect(matchesSearch(row,selected,cached,albums,{bpm:100,key:null})).toBe(false)
  expect(matchesSearch(row,{...defaults(),key:'missing'},cached,albums)).toBe(true)
  expect(matchesSearch(row,{...defaults(),key:'missing'},cached,albums,{bpm:100,key:null})).toBe(false)
  expect(matchesSearch(row,{...defaults(),fromBpm:0},cached,albums)).toBe(false)
  expect(matchesSearch(row,{...defaults(),toSec:0},cached,albums)).toBe(false)
  expect(matchesSearch({...row,duration_ms:0},{...defaults(),fromSec:0},cached,albums)).toBe(false)
})

it('у каждого сервиса своя доступность и год берётся только с совпавшего альбома', () => {
  expect(matchesSearch(row,selected,new Set(),albums,facts)).toBe(false)
  expect(matchesSearch(row,{...selected,service:'ym'},cached,albums,facts)).toBe(false)
  expect(matchesSearch(row,selected,cached,new Map(),facts)).toBe(false)
  expect(matchesSearch({...row,release_year:2024},selected,cached,new Map(),facts)).toBe(true)
  expect(matchesSearch(row,selected,cached,albums,{bpm:120.01,key:0})).toBe(false)
  expect(hasFilters(defaults())).toBe(false)
  expect(invalidRange({...selected,fromSec:188})).toBe(true)
  expect(invalidRange({...selected,toBpm:90})).toBe(true)
})

it('отдельное хранение по серверу и пользователю, без путей и ссылок', () => {
  expect(searchOwner('https://one.test','1')).not.toBe(searchOwner('https://two.test','1'))
  expect(searchOwner('https://one.test','1')).not.toBe(searchOwner('https://one.test','2'))
  expect(searchOwner('https://one.test',null)).toBeNull()
  const item = {query:'Песня',source:'all',filters:selected}
  const records = [item,{...item,query:'https://test.invalid/a'},{...item,filters:{...selected,key:24}},{...item,source:'unknown'}]
  expect(savedSearches(JSON.stringify(records))).toEqual([item])
  expect(savedSearches('[')).toEqual([])
  expect(saveableQuery('file:///music')).toBe(false)
  expect(saveableQuery('track / path')).toBe(false)
})
