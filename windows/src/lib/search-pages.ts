import type { PagedSource, SearchItems, SearchKind, SearchPage } from './api'
import type { ServiceId } from './services'

export const kinds = ['tracks', 'artists', 'albums', 'playlists'] as const
export type RequestKind = SearchKind | 'more'
export interface SearchRequest {
  src: ServiceId
  kind: RequestKind
  cursor: number | null
  busy: boolean
  error: string
  disconnected: boolean
  reconnect?: boolean
}

export function paged(src: ServiceId): src is PagedSource {
  return src === 'sc' || src === 'ym' || src === 'sp'
}

export function requests(order: ServiceId[]): SearchRequest[] {
  return order.flatMap(src => {
    const groups: readonly RequestKind[] = paged(src) ? kinds : ['tracks', 'more']
    return groups.map(kind => ({ src, kind, cursor: 0, busy: false, error: '', disconnected: false }))
  })
}

export const emptyItems = (): SearchItems => ({ tracks: [], artists: [], albums: [], playlists: [] })

export function appendUnique<T extends { ref: string }>(rows: T[], incoming: T[]): T[] {
  const seen = new Set(rows.map(row => row.ref))
  const out = rows.slice()
  for (const row of incoming) {
    if (seen.has(row.ref)) continue
    seen.add(row.ref)
    out.push(row)
  }
  return out
}

// Одна пустая страница не означает конец. Дальше продолжаем только по действию пользователя.
export async function readPage(kind: SearchKind, cursor: number, load: (cursor: number) => Promise<SearchPage>): Promise<SearchPage> {
  for (let attempt = 0; ; attempt++) {
    const page = await load(cursor)
    const next = page.nextCursor
    if (page.exhausted || next === null || !Number.isSafeInteger(next) || next <= cursor)
      return { ...page, exhausted: true, nextCursor: null }
    if (page.items[kind].length || attempt) return page
    cursor = next
  }
}

export async function withTimeout<T>(request: Promise<T>): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined
  try {
    return await Promise.race([request, new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(new Error('timeout')), 15000)
    })])
  } finally {
    clearTimeout(timer)
  }
}
