import { parseRef } from '../../lib/services'

/** Статистика может содержать имя без надёжной ссылки. Ссылку на трек, альбом или неверный id не открываем как артиста. */
export function profileArtistRef(ref: string | null | undefined): string | null {
  const parsed = parseRef(ref)
  return ref && parsed?.kind === 'artist' && parsed.service.implemented && /^[^:]+:[^\s:/?#]+$/.test(ref) ? ref : null
}

interface ArtistCard {
  name: string
  ref: string | null
  avatar_url: string | null
  cover_url?: string | null
}

export function profileArtistTarget(artist: Pick<ArtistCard, 'name' | 'ref'>, offline: boolean) {
  const ref = profileArtistRef(artist.ref)
  if (ref) return { page: 'artist' as const, ref }
  const name = artist.name.trim()
  return !offline && name ? { page: 'search' as const, name } : null
}

function nameKey(name: string) {
  return name.normalize('NFC').trim().replace(/\s+/g, ' ').toLowerCase()
}

/** Берём только уже видимую карточку этого профиля. При неоднозначном имени не выбираем исполнителя/картинку за слушателя. */
export function artistWithProfileEvidence<T extends ArtistCard>(artist: T, top: readonly ArtistCard[]): T {
  const ref = profileArtistRef(artist.ref)
  const matches = top.filter((a) => nameKey(a.name) === nameKey(artist.name) && (!ref || profileArtistRef(a.ref) === ref))
  if (matches.length !== 1) return artist
  const same = matches[0]
  return { ...artist, ref: ref ?? profileArtistRef(same.ref), avatar_url: artist.avatar_url || same.avatar_url, cover_url: artist.cover_url || same.cover_url }
}
