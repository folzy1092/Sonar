// История поиска (локально, store/search.rs): запросы и открытые из поиска результаты. Показывается
// под строкой поиска, когда поле пустое; чистится там же и в «Хранилище».
import { account } from './account.svelte'
import { onImportScopeChange } from './import-scope'
import { settings } from './settings.svelte'
import { api } from './api'
import { isCatalogInput } from './catalog-external'

export interface SearchEntry {
  kind: 'query' | 'track' | 'artist' | 'album' | 'playlist'
  query: string
  ref?: string | null
  title?: string | null
  subtitle?: string | null
  cover_url?: string | null
  at?: number
}

class SearchHistory {
  items = $state<SearchEntry[]>([])
  private loaded = false
  private generation = 0
  private session = -1

  constructor() {
    onImportScopeChange(() => {
      this.generation++
      this.loaded = false
      this.items = []
    })
  }

  syncSession() {
    if (this.session === account.sessionGeneration) return
    this.session = account.sessionGeneration
    this.generation++
    this.loaded = false
    this.items = []
  }

  async load(force = false) {
    this.syncSession()
    if (this.loaded && !force) return
    const request = ++this.generation
    this.loaded = true
    try {
      const rows = await api.searchHistory(20, settings.verifiedProfileStamp())
      if (request === this.generation && this.session === account.sessionGeneration) this.items = rows.filter(row => !isCatalogInput(row.query))
    } catch {
      if (request === this.generation) this.loaded = false
    }
  }

  /** Записать и сразу показать наверху (повтор — без дубля, как в базе). */
  add(e: SearchEntry) {
    if (isCatalogInput(e.query) || (e.kind === 'query' && !e.query.trim())) return
    this.syncSession()
    this.generation++
    const same = (x: SearchEntry) => (e.kind === 'query' ? x.kind === 'query' && x.query.toLowerCase() === e.query.trim().toLowerCase() : x.kind === e.kind && x.ref === e.ref)
    this.items = [{ ...e, query: e.query.trim() }, ...this.items.filter((x) => !same(x))].slice(0, 20)
    void api.addSearchHistory(e, settings.verifiedProfileStamp()).catch(() => {})
  }

  async clear() {
    this.generation++
    this.items = []
    await api.clearSearchHistory(settings.verifiedProfileStamp()).catch(() => {})
  }
}

export const searchHistory = new SearchHistory()
