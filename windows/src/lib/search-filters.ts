import type { Album, Track } from './api'
import type { SearchSource } from '../app/search.svelte'
import { byId, serviceOf } from './services'

export interface SearchFilters {
  service: SearchSource
  offline: boolean
  year?: number
  fromSec?: number
  toSec?: number
  fromBpm?: number
  toBpm?: number
  key: 'any' | 'missing' | number
}

export type SavedSearch = { query: string; source: SearchSource; filters: SearchFilters; localOnly?: boolean }
export type AnalysisFacts = { bpm: number; key: number | null }

export const defaults = (): SearchFilters => ({service:'all', offline:false, key:'any'})
export const usesAnalysis = (f: SearchFilters) => f.fromBpm != null || f.toBpm != null || f.key !== 'any'
export const hasFilters = (f: SearchFilters) => f.service !== 'all' || f.offline || f.year != null ||
  f.fromSec != null || f.toSec != null || usesAnalysis(f)
export const invalidRange = (f: SearchFilters) =>
  (f.fromSec != null && f.toSec != null && f.fromSec > f.toSec) ||
  (f.fromBpm != null && f.toBpm != null && f.fromBpm > f.toBpm)

export function matchesSearch(track: Track, f: SearchFilters, offline: ReadonlySet<string>,
                              albums: ReadonlyMap<string, Pick<Album, 'year' | 'released'>>, analysis?: AnalysisFacts): boolean {
  if (f.service !== 'all' && f.service !== serviceOf(track.ref)) return false
  if (f.offline && !offline.has(track.ref)) return false
  if (f.year != null) {
    const album = track.album && albums.get(track.album.ref)
    const year = track.release_year ?? album?.year ?? Number(album?.released?.match(/^(\d{4})(?:-|$)/)?.[1])
    if (year !== f.year) return false
  }
  if (f.fromSec != null || f.toSec != null) {
    const seconds = track.duration_ms / 1000
    if (!(seconds > 0) || seconds < (f.fromSec ?? 0) || seconds > (f.toSec ?? Infinity)) return false
  }
  if (f.key === 'missing' && analysis) return false
  if (typeof f.key === 'number' && analysis?.key !== f.key) return false
  if (f.fromBpm != null || f.toBpm != null) {
    if (!analysis || !(analysis.bpm > 0) || analysis.bpm < (f.fromBpm ?? 0) || analysis.bpm > (f.toBpm ?? Infinity)) return false
  }
  return true
}

function source(value: unknown): value is SearchSource {
  return value === 'all' || (typeof value === 'string' && byId(value)?.implemented === true && byId(value)?.id === value)
}

export function saveableQuery(query: string) {
  const text = query.trim()
  return !!text && text.length <= 256 && !/(?:[a-z][a-z0-9+.-]*:|www\.|[/\\]|[\u0000-\u001f]|(?:^|\s)\S+\.(?:com|ru|net|org|io|be|app)(?:$|\s))/i.test(text)
}

export function savedSearches(raw: string | null): SavedSearch[] {
  try {
    const list: unknown = JSON.parse(raw ?? '[]')
    if (!Array.isArray(list)) return []
    return list.flatMap((item): SavedSearch[] => {
      if (!item || typeof item.query !== 'string' || !saveableQuery(item.query) || !source(item.source)) return []
      const f = item.filters
      if (!f || !source(f.service) || typeof f.offline !== 'boolean' ||
          !(f.key === 'any' || f.key === 'missing' || (Number.isInteger(f.key) && f.key >= 0 && f.key < 24))) return []
      const filters: SearchFilters = {service:f.service, offline:f.offline, key:f.key}
      for (const field of ['year','fromSec','toSec','fromBpm','toBpm'] as const) {
        const n = f[field]
        if (n == null) continue
        if (!Number.isFinite(n) || n < 0 || (field === 'year' && (!Number.isInteger(n) || n < 1000 || n > 9999))) return []
        filters[field] = n
      }
      return invalidRange(filters) ? [] : [{ query:item.query.trim(), source:item.source, filters, ...(item.localOnly === true && {localOnly:true}) }]
    })
  } catch { return [] }
}

export function searchOwner(server: string, id: string | null): string | null {
  if (!id) return null
  try {
    const { origin, protocol } = new URL(server)
    if (protocol === 'https:' || protocol === 'http:') return 'sonar:search:v1:' + JSON.stringify([origin, id])
  } catch { /* Профиль ещё не выбран. */ }
  return null
}
