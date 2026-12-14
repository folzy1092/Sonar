// Релизы на странице исполнителя: без дублей (explicit и clean одного релиза) и синглы/EP отдельно от альбомов.
// Менять в обоих местах: iPhone `ios/Sonar/Core/Library/ArtistAlbums.swift` и Android `core/model/ArtistAlbums.kt`.
import type { Album } from './api'

/** Ключ дубля: заголовок без регистра и пробелов по краям + вид + год + число треков.
 *  Без вида (`kind`) или без числа треков (YouTube Music отдаёт 0) релизы не сравнить — ключа нет, склеивать нельзя. */
function dupKey(a: Album): string | null {
  if (!a.kind || !(a.track_count > 0)) return null
  return `${a.title.trim().toLowerCase()}|${a.kind}|${a.year ?? ''}|${a.track_count}`
}

/** Сначала убирает дубли (остаётся первый; только релизы с известным видом и числом треков), затем
 *  single / ep → `singles`, остальное → `albums`. Порядок сохраняется. */
export function groupAlbums(albums: Album[]): { albums: Album[]; singles: Album[] } {
  const seen = new Set<string>()
  const out = { albums: [] as Album[], singles: [] as Album[] }
  for (const a of albums) {
    const key = dupKey(a)
    if (key !== null) {
      if (seen.has(key)) continue
      seen.add(key)
    }
    ;(a.kind === 'single' || a.kind === 'ep' ? out.singles : out.albums).push(a)
  }
  return out
}
