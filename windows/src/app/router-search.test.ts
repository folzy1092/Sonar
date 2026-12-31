import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('../lib/actions', () => ({ action: vi.fn() }))
import { Router } from './router.svelte'
import { search } from './search.svelte'
import { offline } from '../lib/offline.svelte'
import { accountScopeChanged } from '../lib/library-scope'

beforeEach(() => { offline.on = false; search.clear() })

describe('search history entries', () => {
  it('restores text, provider, category and occurrence on Back and Forward', () => {
    const nav = new Router()
    nav.go('search')
    search.query = 'first'; search.source = 'ym'; search.tab = 'Артисты'
    Object.assign(search.position(false), { key:'artist:yma:7', top:85, left:11 })
    nav.go('artist', 'yma:7')
    // A second visit, not just another render of the same search.
    search.query = 'second'; search.source = 'sc'; search.tab = 'Треки'
    nav.go('search')
    nav.back(); nav.back()
    expect([search.query, search.source, search.tab]).toEqual(['first', 'ym', 'Артисты'])
    expect(search.position(false)).toMatchObject({key:'artist:yma:7', top:85, left:11})
    nav.forward(); nav.forward()
    expect([search.query, search.source, search.tab]).toEqual(['second', 'sc', 'Треки'])
  })

  it('restores offline intent, but never a draft from a revoked profile', () => {
    const nav = new Router()
    nav.go('search')
    search.restoreText('offline draft', true)
    nav.go('home')
    search.query = ''
    nav.back()
    expect(search.localOnly).toBe(true)
    nav.forward()
    nav.forgetSearches()
    search.clear()
    nav.back()
    expect(search.query).toBe('')
    expect(search.localOnly).toBe(false)
  })
})

describe('other versions', () => {
  it('uses the original metadata, selects all sources and keeps editions separate on return', () => {
    search.forArtist('Another artist'); search.source = 'sc'
    const nav = new Router()
    expect(search.forTrackVersions({ ref: 'ym:12', artist: 'Synthetic Artist ', title: 'Track  (Clean)' })).toBe(true)
    expect([search.query, search.tab, search.source, search.artistQuery, search.versions]).toEqual(
      ['Synthetic Artist Track', 'Треки', 'ym', null, true])
    nav.go('search'); nav.go('artist', 'sca:fixture'); search.query = 'unrelated';
    expect(search.versions).toBe(false)
    nav.back()
    expect(search.versions).toBe(true)
    expect(search.query).toBe('Synthetic Artist Track')
    search.source = 'yt'
    search.edit('Synthetic Artist Track Edited')
    expect(search.versions).toBe(true)
    expect(search.source).toBe('yt')
    search.query = 'ordinary'
    expect(search.versions).toBe(false)
    expect(search.source).toBe('sc')
  })

  it('won’t start an online lookup offline or retain selection across accounts', () => {
    offline.on = true
    expect(search.forTrackVersions({ ref: 'ym:12', artist: 'A', title: 'T' })).toBe(false)
    expect(search.query).toBe('')
    offline.on = false
    expect(search.forTrackVersions({ ref: 'ym:12', artist: 'A', title: '' })).toBe(false)
    expect(search.forTrackVersions({ ref: 'ym:12', artist: 'A', title: 'T' })).toBe(true)
    accountScopeChanged(true)
    expect([search.query, search.versions]).toEqual(['', false])
  })
})

describe('metadata-only catalogs use the same search source controls', () => {
  it('keeps catalog selection out of the native provider field and normalizes categories', () => {
    search.tab = 'Плейлисты'
    search.submitCatalog('apple')
    expect([search.source, search.catalog, search.tab]).toEqual(['all', 'apple', 'Треки'])
    search.query = 'Synthetic query'
    search.submit()
    expect(search.catalog).toBe('apple')
    search.submit('sc')
    expect([search.source, search.catalog]).toEqual(['sc', null])
    search.submitCatalog('deezer')
    search.tab = 'Плейлисты'
    expect(search.snapshot().catalog).toBe('deezer')
    search.forArtist('Another artist')
    expect(search.catalog).toBeNull()
  })
  it('restores selected catalog but not across account changes or version comparisons', () => {
    search.query = 'Synthetic query'
    search.submitCatalog('deezer')
    search.tab = 'Альбомы'
    const snapshot = search.snapshot()
    search.clear()
    search.restore(snapshot)
    expect([search.catalog, search.tab]).toEqual(['deezer', 'Альбомы'])
    expect(search.forTrackVersions({ ref:'ym:9', artist:'A', title:'T' })).toBe(true)
    expect(search.catalog).toBeNull()
    search.query = 'other'
    search.submitCatalog('apple')
    accountScopeChanged(true)
    expect(search.catalog).toBeNull()
  })
})
