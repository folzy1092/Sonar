import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
const src = readFileSync(new URL('./MixPage.svelte', import.meta.url), 'utf8')
const save = src.slice(src.indexOf('async function save()'),src.indexOf('async function pick('))

describe('recommendation toggle is wired to the exact snapshot', () => {
  it('the original save-to-mine plain-copy path is no longer called', () => {
    expect(src).not.toContain('saveToMine')
    expect(src).toContain("const shelf = id === 'new' ? 'discoveries' : id")
    expect(src).toContain('api.recommendationState(shelf, currentTitle, word, trackRefs)')
    expect(save).toContain('api.saveRecommendation(shelf, currentTitle, word,')
  })
  it('prevents a second click before any awaited operation and releases the guard on failure', () => {
    expect(save).toContain('if (!items.length || saving || !saved) return')
    expect(save.indexOf('saving = true')).toBeLessThan(save.indexOf('await '))
    expect(save).toMatch(/finally\s*\{\s*if\s*\(currentScope\(\)\)\s*saving = false/)
    expect(src).toMatch(/onLibraryScopeChange\(changed => \{[^}]*saving = false/)
    expect(save).toContain('const currentScope = () => epoch === importScopeEpoch()')
    expect(src).toContain('disabled={saving || !items.length || !saved}')
  })
  it('removes only the selected copy after explicit confirmation and a current scope check', () => {
    expect(save).toContain('if (!await confirm.ask(')
    expect(save).toContain('|| !current()) return')
    expect(save).toContain('api.removeRecommendation(shelf, currentTitle, word, trackRefs, state.scopeToken, p.id)')
    expect(src).toContain("t(saved?.playlist ? 'Убрать из моих плейлистов' : 'В мои плейлисты')")
    expect(src).toContain('JSON.stringify([scopeEpoch, shelf, refs, title, copyWord])')
    expect(save).toContain('library.refreshPlaylists(currentScope, false)')
    expect(save).toContain('library.applyPlaylistReceipt({ removed: p.id }, currentScope)')
  })
})
