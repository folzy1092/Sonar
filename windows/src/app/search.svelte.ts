// Состояние строки поиска: запрос и выбранный источник.
import { onImportScopeChange } from '../lib/import-scope'
import type { Source } from '../lib/api'

export type { Source }
/** 'all' — единый поиск по всем сервисам (lib/unified-search.ts). */
export type SearchSource = Source | 'all'

class SearchState {
  query = $state('')
  source = $state<SearchSource>('all')
  artistQuery = $state<string | null>(null)

  forArtist(name: string) {
    this.artistQuery = name
    this.source = 'all'
    this.query = name
  }
}

export const search = new SearchState()

onImportScopeChange(() => {
  search.query = ''
  search.artistQuery = null
  search.source = 'all'
})
