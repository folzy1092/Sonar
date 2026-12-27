import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('../lib/actions', () => ({ action: vi.fn() }))
import { Router } from './router.svelte'
import { search } from './search.svelte'

beforeEach(() => search.clear())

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
