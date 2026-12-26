// Состояние строки поиска: запрос и выбранный источник.
import { onImportScopeChange } from '../lib/import-scope'
import { offline } from '../lib/offline.svelte'
import type { Source } from '../lib/api'

export type { Source }
/** 'all' — единый поиск по всем сервисам (lib/unified-search.ts). */
export type SearchSource = Source | 'all'

export const SEARCH_TABS = ['Все', 'Треки', 'Артисты', 'Альбомы', 'Плейлисты'] as const
export interface SearchPosition {
  context: string
  key?: string
  top: number
  left: number
}

class SearchState {
  private text = $state('')
  private local = $state(false)

  // При возврате на страницу помним, в каком режиме был введён запрос.
  // Возврат сети сам по себе не разрешает отправлять текст или разбирать ссылку.
  get query() { return this.text }
  set query(value: string) {
    this.text = value
    this.local = !!value.trim() && offline.on
  }
  get localOnly() { return this.local || offline.on }

  submit(source = this.source) {
    if (offline.on) return
    this.source = source
    this.local = false
  }

  source = $state<SearchSource>('all')
  artistQuery = $state<string | null>(null)
  tab = $state<(typeof SEARCH_TABS)[number]>('Все')
  private last: SearchPosition | null = null

  // Возврат восстанавливает только текущую выдачу и не сохраняет запрос на диске.
  position(offline: boolean) {
    const context = JSON.stringify([this.source, this.query, this.tab, offline])
    if (context !== this.last?.context) this.last = { context, top: 0, left: 0 }
    return this.last
  }

  clear() {
    this.query = ''
    this.artistQuery = null
    this.source = 'all'
    this.tab = 'Все'
    this.last = null
  }

  forArtist(name: string) {
    this.tab = 'Артисты'
    this.artistQuery = name
    this.source = 'all'
    this.query = name
  }
}

export const search = new SearchState()

onImportScopeChange(() => search.clear())
