// Состояние строки поиска: запрос и выбранный источник.
import { searchRoute } from './search-route'
import { onImportScopeChange } from '../lib/import-scope'
import { offline } from '../lib/offline.svelte'
import type { Source, Track } from '../lib/api'
import { trackVersionsQuery } from '../lib/local'

export type { Source }
/** 'all' — единый поиск по всем сервисам (lib/unified-search.ts). */
export type SearchSource = Source | 'all'
export type CatalogSource = 'apple' | 'deezer'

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
  catalog?: CatalogSource
  tab: typeof SEARCH_TABS[number]
  localOnly: boolean
  artist: string | null
  versions: boolean
  ordinarySource: SearchSource
  place: SearchPosition | null
  openedListCode: string | null
}

class SearchState {
  focusRequest = $state(0)
  serviceGeneration = $state(0)
  invalidateServices() {
    this.serviceGeneration++
    this.last = null
  }
  private text = $state('')
  private local = $state(false)
  private comparing = $state(false)
  private priorSource: SearchSource = 'all'
  get versions(): boolean { return this.comparing }
  set versions(value: boolean) {
    if (value === this.comparing) return
    if (value) { this.priorSource = this.source; this.catalog = null }
    else this.source = this.priorSource
    this.comparing = value
  }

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
    else if (this.versions && value.trim()) {
      // Text refinements keep the temporary source. Direct new query contexts don't.
      this.text = value
      this.local = offline.on
    } else this.query = value
  }

  submit(source?: SearchSource) {
    if (offline.on) return
    if (source !== undefined) { this.source = source; this.catalog = null }
    this.local = false
  }

  submitCatalog(provider: CatalogSource) {
    if (offline.on || this.versions) return
    this.source = 'all' // catalog is metadata only; never send it to the native provider RPC
    this.catalog = provider
    if (this.tab === 'Все' || (provider === 'apple' && this.tab === 'Плейлисты')) this.tab = 'Треки'
    this.local = false
  }

  catalog = $state<CatalogSource | null>(null)
  private nativeSource = $state<SearchSource>('all')
  get source(): SearchSource { return this.nativeSource }
  set source(value: SearchSource) { this.nativeSource = value; this.catalog = null }
  artistQuery = $state<string | null>(null)
  tab = $state<(typeof SEARCH_TABS)[number]>('Все')
  private last: SearchPosition | null = null
  openedListCode: string | null = null

  snapshot(): SearchSnapshot {
    return { text:this.query, source:this.source, tab:this.tab, localOnly:this.localOnly, artist:this.artistQuery,
      place:this.last && {...this.last}, openedListCode:this.openedListCode, versions:this.versions, ordinarySource:this.versions ? this.priorSource : this.source,
      ...(this.catalog && !this.versions ? {catalog: this.catalog} : {}) }
  }

  restore(state: SearchSnapshot) {
    this.restoreText(state.text, state.localOnly)
    this.source = state.ordinarySource
    this.versions = state.versions
    this.source = state.source
    this.catalog = state.versions ? null : state.catalog ?? null
    this.tab = state.tab
    this.artistQuery = state.artist
    this.last = state.place && {...state.place}
    this.openedListCode = state.openedListCode
  }

  get restoreResult() { return !!this.last?.key }

  // Возврат восстанавливает только текущую выдачу и не сохраняет запрос на диске.
  position(offline: boolean) {
    const context = JSON.stringify([this.source, this.query, this.tab, offline, this.versions, this.serviceGeneration, ...(this.catalog ? [this.catalog] : [])])
    if (context !== this.last?.context) this.last = { context, top: 0, left: 0 }
    return this.last
  }

  clear() {
    this.query = ''
    this.catalog = null
    this.artistQuery = null
    this.source = 'all'
    this.tab = 'Все'
    this.last = null
    this.openedListCode = null
  }

  /** Search actual catalog results, not an edition resolver. It never requests playback. */
  forTrackVersions(track: Pick<Track, 'title' | 'artist' | 'ref'>): boolean {
    const query = trackVersionsQuery(track)
    if (!query || offline.on) return false
    this.artistQuery = null
    this.openedListCode = null
    this.tab = 'Треки'
    this.query = query
    this.versions = true
    // Yandex track: first look in its own catalog. A disconnected account gets
    // the existing authentication/empty state, never an unsolicited SC lookup.
    this.source = track.ref.startsWith('ym:') ? 'ym' : 'all'
    this.last = null
    return true
  }

  forArtist(name: string) {
    this.catalog = null
    this.tab = 'Артисты'
    this.artistQuery = name
    this.query = name
    this.source = 'all'
  }
}

export const search = new SearchState()
searchRoute.context = search

onImportScopeChange(() => search.clear())
