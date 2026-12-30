import { describe, expect, it } from 'vitest'
import { readCache, shelfState, writeCache } from './service-shelf'

const base = { statusKnown: true, connected: true, loaded: true, shown: 0, failed: false }

describe('полка плейлистов сервиса (PACK_1 §7)', () => {
  it('пока список не пришёл — грузится, а не «всё перенесено»', () => {
    expect(shelfState({ ...base, loaded: false })).toBe('loading')
    expect(shelfState({ ...base, statusKnown: false })).toBe('loading')
  })
  it('пусто — только когда ответ пришёл', () => {
    expect(shelfState(base)).toBe('empty')
    expect(shelfState({ ...base, failed: true })).toBe('error')
    expect(shelfState({ ...base, connected: false })).toBe('off')
  })
  it('у сервиса нет плейлистов вовсе — не «всё перенесено»', () => {
    expect(shelfState({ ...base, total: 0 })).toBe('none')
    expect(shelfState({ ...base, total: 2 })).toBe('empty')
  })
  it('пока свои плейлисты не загружены — скелет, а не мелькание перенесённых', () => {
    expect(shelfState({ ...base, shown: 3, libraryReady: false })).toBe('loading')
    expect(shelfState({ ...base, shown: 3, libraryReady: true })).toBe('list')
  })
  it('кэш показывается сразу, пока свежий список грузится', () => {
    expect(shelfState({ ...base, loaded: false, shown: 3 })).toBe('list')
  })
  it('кэш переживает битое хранилище', () => {
    const mem = new Map<string, string>()
    const st = { getItem: (k: string) => mem.get(k) ?? null, setItem: (k: string, v: string) => void mem.set(k, v) }
    writeCache({ sc: [{ ref: 'scpl:1', title: 'A', owner: '', cover_url: null, track_count: 1 }] }, st)
    expect(readCache(st).sc[0].ref).toBe('scpl:1')
    mem.set('sonar.service_playlists', '{oops')
    expect(readCache(st)).toEqual({})
    mem.set('sonar.service_playlists', '{"sc": 1, "ym": []}')
    expect(readCache(st)).toEqual({})
    writeCache({ ym: [{ref:'ympl:1:2',title:'Private fixture',owner:'Old account',cover_url:null,track_count:1}], sc: [] },st)
    expect(readCache(st)).toEqual({ sc:[] })
    expect(mem.get('sonar.service_playlists')).not.toContain('Private fixture')
  })
})
