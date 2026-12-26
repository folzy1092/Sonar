// История поиска (локально, store/search.rs): запросы и открытые из поиска результаты. Показывается
// под строкой поиска, когда поле пустое; чистится там же и в «Хранилище».
import { onImportScopeChange } from './import-scope'
import { settings } from './settings.svelte'
import { api } from './api'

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
  private version = 0

  constructor() {
    onImportScopeChange(() => {
      this.version++
      this.loaded = false
      this.items = []
    })
  }

  async load(force = false) {
    if (this.loaded && !force) return
    this.loaded = true
    const version = ++this.version
    try {
      const items = await api.searchHistory(20, settings.verifiedProfileStamp())
      if (version === this.version) this.items = items
    } catch {
      if (version === this.version) this.loaded = false
    }
  }

  /** Записать и сразу показать наверху (повтор — без дубля, как в базе). */
  add(e: SearchEntry) {
    if (e.kind === 'query' && !e.query.trim()) return
    this.version++
    const same = (x: SearchEntry) => (e.kind === 'query' ? x.kind === 'query' && x.query.toLowerCase() === e.query.trim().toLowerCase() : x.kind === e.kind && x.ref === e.ref)
    this.items = [{ ...e, query: e.query.trim() }, ...this.items.filter((x) => !same(x))].slice(0, 20)
    void api.addSearchHistory(e, settings.verifiedProfileStamp()).catch(() => {})
  }

  async clear() {
    this.version++
    this.items = []
    await api.clearSearchHistory(settings.verifiedProfileStamp()).catch(() => {})
  }
}

export const searchHistory = new SearchHistory()
