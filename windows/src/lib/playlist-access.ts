import type { Playlist } from './api'

/** Порядок из хранилища до фильтров. Одинаковые ref могут иметь разные права в одном списке. */
export const FREE_ROWS = 500
export type ListCapacity = 500 | 2000 | null

export class PlaylistAccess {
  private readonly allowed: Set<string> | null
  readonly remaining: number | null
  readonly playableCount: number

  constructor(ids: readonly string[], limit: ListCapacity) {
    this.remaining = limit === null ? null : Math.max(0, limit - ids.length)
    // Как на сервере, старые личные коллекции Deep больше 2000 не урезаем.
    this.playableCount = limit === 500 ? Math.min(ids.length, limit) : ids.length
    this.allowed = limit === FREE_ROWS ? new Set(ids.slice(0, this.playableCount)) : null
  }

  allows(id: string | undefined): boolean {
    return this.allowed === null || (!!id && this.allowed.has(id))
  }

  queue<T extends { item_id?: string }>(rows: T[]): T[] {
    return this.allowed ? rows.filter(row => this.allows(row.item_id)) : rows
  }
}

function isLimited(pl: Pick<Playlist, 'owner' | 'collaborators'>, testFree: boolean) {
  return testFree && !pl.owner && !pl.collaborators.length
}

/** В карточке есть только счётчик, в открытом списке ещё и сами строки. */
export function additionRoom(pl: Playlist | null, testFree: boolean): number | null {
  if (!pl) return testFree ? FREE_ROWS : null
  if (!isLimited(pl, testFree)) return null
  return Math.max(0, FREE_ROWS - Math.max(pl.track_count, pl.tracks?.length ?? 0))
}

export function ordinaryAccess(
  playlist: Pick<Playlist, 'owner' | 'collaborators'>,
  rows: readonly {item_id?: string}[],
  testFree: boolean,
): PlaylistAccess | null {
  if (!isLimited(playlist, testFree)) return null
  return new PlaylistAccess(rows.map(row => row.item_id ?? ''), FREE_ROWS)
}

export function playableEntries(pl: Playlist, testFree: boolean) {
  const rows = pl.tracks ?? []
  return ordinaryAccess(pl, rows, testFree)?.queue(rows) ?? rows
}
