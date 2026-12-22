// Состояние строки поиска: запрос и выбранный источник.
import { tick } from 'svelte'
import type { Source } from '../lib/api'

export type { Source }
/** 'all' — единый поиск по всем сервисам (lib/unified-search.ts). */
export type SearchSource = Source | 'all'

class SearchState {
  query = $state('')
  source = $state<SearchSource>('all')
  artistQuery = $state<string | null>(null)

  field?: HTMLInputElement

  async focus() {
    await tick()
    this.field?.focus()
  }

  forArtist(name: string) {
    this.artistQuery = name
    this.source = 'all'
    this.query = name
  }
}

export const search = new SearchState()
