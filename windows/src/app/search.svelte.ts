// Состояние строки поиска: запрос и выбранный источник.
import { searchRoute } from './search-route'
import { onImportScopeChange } from '../lib/import-scope'
import { offline } from '../lib/offline.svelte'
import type { Source, Track } from '../lib/api'
import { trackVersionsQuery } from '../lib/local'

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

export interface SearchSnapshot {
  text: string
  source: SearchSource
  tab: typeof SEARCH_TABS[number]
  localOnly: boolean
  artist: string | null
  versions: boolean
  place: SearchPosition | null
  openedListCode: string | null
}

class SearchState {
  focusRequest = $state(0)
  private text = $state('')
  private local = $state(false)
  versions = $state(false)

  constructor() {
    // Режим может поменяться и на другой странице. После этого прежний запрос
    // остаётся местным, даже если соединение вернулось до отрисовки.
    offline.onChange(on => {
      if (on && this.text.trim()) this.local = true
    })
  }

  // При возврате на страницу помним, в каком режиме был введён запрос.
  // Возврат сети сам по себе не разрешает отправлять текст или разбирать ссылку.
  get query() { return this.text }
  set query(value: string) {
    this.text = value
    this.versions = false
    this.local = !!value.trim() && offline.on
  }
  get localOnly() { return this.local || offline.on }

  restoreText(query: string, localOnly: boolean) {
    this.query = query
    if (localOnly) this.local = true
  }

  // Повторное событие ввода и крайние пробелы не подтверждают отправку.
  // Явный выбор трека, артиста или истории устанавливает query напрямую.
  edit(value: string) {
    if (this.text.trim() === value.trim() && this.local) this.text = value
    else {
      // A user may remove an edition suffix or refine the version query here.
      // Direct assignments (new track/artist/history contexts) reset the mode.
      const comparing = this.versions
      this.query = value
      if (comparing && value.trim()) this.versions = true
    }
  }

  submit(source = this.source) {
    if (offline.on) return
    this.source = source
    this.local = false
  }

  source = $state<SearchSource>('all')
  artistQuery = $state<string | null>(null)
  tab = $state<(typeof SEARCH_TABS)[number]>('Все')
  private last: SearchPosition | null = null
  openedListCode: string | null = null

  snapshot(): SearchSnapshot {
    return { text:this.query, source:this.source, tab:this.tab, localOnly:this.localOnly, artist:this.artistQuery,
      place:this.last && {...this.last}, openedListCode:this.openedListCode, versions:this.versions }
  }

  restore(state: SearchSnapshot) {
    this.restoreText(state.text, state.localOnly)
    this.source = state.source
    this.tab = state.tab
    this.artistQuery = state.artist
    this.versions = state.versions
    this.last = state.place && {...state.place}
    this.openedListCode = state.openedListCode
  }

  get restoreResult() { return !!this.last?.key }

  // Возврат восстанавливает только текущую выдачу и не сохраняет запрос на диске.
  position(offline: boolean) {
    const context = JSON.stringify([this.source, this.query, this.tab, offline, this.versions])
    if (context !== this.last?.context) this.last = { context, top: 0, left: 0 }
    return this.last
  }

  clear() {
    this.query = ''
    this.artistQuery = null
    this.source = 'all'
    this.tab = 'Все'
    this.last = null
    this.openedListCode = null
  }

  /** Search actual catalog results, not an edition resolver. It never requests playback. */
  forTrackVersions(track: Pick<Track, 'title' | 'artist'>): boolean {
    const query = trackVersionsQuery(track)
    if (!query || offline.on) return false
    this.artistQuery = null
    this.openedListCode = null
    this.source = 'all'
    this.tab = 'Треки'
    this.query = query
    this.versions = true
    this.last = null
    return true
  }

  forArtist(name: string) {
    this.tab = 'Артисты'
    this.artistQuery = name
    this.source = 'all'
    this.query = name
  }
}

export const search = new SearchState()
searchRoute.context = search

onImportScopeChange(() => search.clear())
