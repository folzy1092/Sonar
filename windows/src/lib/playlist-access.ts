import type { Playlist } from './api'

/** Порядок из хранилища до фильтров. Одинаковые ref могут иметь разные права в одном списке. */
export type ListCapacity = 500 | 2000 | null

export class PlaylistAccess {
  private readonly allowed: Set<string> | null
  readonly remaining: number | null
  readonly playableCount: number

  constructor(ids: readonly string[], limit: ListCapacity) {
    this.remaining = limit === null ? null : Math.max(0, limit - ids.length)
    // Как на сервере, старые личные коллекции Deep больше 2000 не урезаем.
    this.playableCount = limit === 500 ? Math.min(ids.length, limit) : ids.length
    this.allowed = this.playableCount < ids.length ? new Set(ids.slice(0, this.playableCount)) : null
  }

  allows(id: string | undefined): boolean {
    return this.allowed === null || (!!id && this.allowed.has(id))
  }

  queue<T extends { item_id?: string }>(rows: T[]): T[] {
    return this.allowed ? rows.filter(row => this.allows(row.item_id)) : rows
  }
}

export function ordinaryAccess(
  playlist: Pick<Playlist, 'owner' | 'collaborators'>,
  rows: readonly {item_id?: string}[],
  testFree: boolean,
): PlaylistAccess | null {
  if (!testFree || playlist.owner || playlist.collaborators.length) return null
  return new PlaylistAccess(rows.map(row => row.item_id ?? ''), 500)
}

export function playableEntries(pl: Playlist, testFree: boolean) {
  const rows = pl.tracks ?? []
  return ordinaryAccess(pl, rows, testFree)?.queue(rows) ?? rows
}
