// Q1–Q5. Только собственный обычный плейлист, полный сохранённый порядок одной ревизии.
// Без подключения к оплате или публичным флагам. Общие примеры — shared/playlist-access-v1.json.
export type CollectionMode = 'off' | 'free' | 'deep'

export function playlistAccess(orderedIds: readonly string[], mode: CollectionMode = 'off') {
  const limit = mode === 'free' ? 500 : mode === 'deep' ? 2000 : null
  // Старые списки Deep не ограничиваем в воспроизведении до решения владельца.
  const allowed = new Set(mode === 'free' ? orderedIds.slice(0, 500) : orderedIds)
  return {
    space: limit === null ? null : Math.max(0, limit - orderedIds.length),
    playable: allowed.size,
    allows: (itemId: string) => allowed.has(itemId),
  }
}

/** Сначала проверяется граница сохранённого порядка, затем применяется порядок экрана.
 * При нажатии закрытой строки нельзя подставить соседний трек. */
export function playlistQueue<T extends { item_id: string }>(
  access: ReturnType<typeof playlistAccess>,
  visible: readonly T[],
  startId?: string,
) {
  const tracks = visible.filter((t) => access.allows(t.item_id))
  const index = startId === undefined ? 0 : tracks.findIndex((t) => t.item_id === startId)
  return index < 0 || !tracks.length ? null : { tracks, index }
}

/** Snapshot of one playlist. Never infer an occurrence from an audio source or a fallback ref.
 * Dispatchers must read a fresh snapshot when committing a delayed action. */
export function playlistSnapshot(playlistId: string, saved: readonly { item_id?: string }[], mode: CollectionMode) {
  const access = playlistAccess(saved.map(row => row.item_id ?? ''), mode)
  const allows = (row: { item_id?: string }) => !!row.item_id && access.allows(row.item_id)
  return {
    allows,
    permits(origin: { playlistId?: string; itemId?: string }) {
      return origin.playlistId !== playlistId || allows({ item_id: origin.itemId })
    },
    queue<T extends { item_id?: string }>(visible: readonly T[], tapped?: T) {
      if (tapped && !allows(tapped)) return null
      return playlistQueue(access, visible.filter((row): row is T & { item_id: string } => !!row.item_id), tapped?.item_id)
    },
  }
}
