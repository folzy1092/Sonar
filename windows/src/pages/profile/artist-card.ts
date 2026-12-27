import { parseRef } from '../../lib/services'

/** Канонические id из серверного ARTIST_ID: даже подтвержденный, но некорректный ref не открываем. */
export function profileArtistRef(ref: string | null | undefined): string | null {
  const parsed = parseRef(ref)
  if (!ref || /\s/.test(ref) || parsed?.kind !== 'artist' || !parsed.service.implemented) return null
  return /^(?:(?:sca|yma):[1-9][0-9]{0,20}|spa:[A-Za-z0-9]{22}|yta:[A-Za-z0-9_-]{1,128})$/.test(ref) ? ref : null
}

interface ArtistCard {
  name: string
  ref: string | null
  ref_verified?: boolean
  avatar_url: string | null
  cover_url?: string | null
}

export function profileArtistVerifiedRef(artist: Pick<ArtistCard, 'ref' | 'ref_verified'>): string | null {
  return artist.ref_verified === true ? profileArtistRef(artist.ref) : null
}

export function profileArtistTarget(artist: Pick<ArtistCard, 'name' | 'ref' | 'ref_verified'>, offline: boolean) {
  const ref = profileArtistVerifiedRef(artist)
  if (ref) return { page: 'artist' as const, ref }
  const name = artist.name.trim()
  return !offline && name ? { page: 'search' as const, name } : null
}

function nameKey(name: string) {
  return name.normalize('NFC').trim().replace(/\s+/g, ' ').toLowerCase()
}

/** Заголовочная карточка должна содержать тот же id и точное имя, не похожий результат поиска. */
export function matchingPortrait(artist: Pick<ArtistCard, 'name' | 'ref' | 'ref_verified'>, card: Pick<ArtistCard, 'name' | 'ref' | 'avatar_url'> | null): string | null {
  if (!card || typeof card.name !== 'string' || profileArtistVerifiedRef(artist) !== card.ref || !card.ref || nameKey(card.name) !== nameKey(artist.name)) return null
  return portraitUrl(card.avatar_url)
}

export function portraitUrl(raw: string | null | undefined): string | null {
  if (!raw) return null
  try {
    const url = new URL(raw)
    if (url.protocol === 'https:' && url.hostname && !url.username && !url.password) return raw
  } catch { /* Нет валидной фотографии. */ }
  return null
}

/** Уже открытая карточка другого блока годится только для того же подтверждённого id.
 * Уникальное совпадение имени само по себе не доказывает личность. */
export function artistWithProfileEvidence<T extends ArtistCard>(artist: T, top: readonly ArtistCard[]): T {
  const ref = profileArtistVerifiedRef(artist)
  if (!ref) return artist
  const matches = top.filter(a => profileArtistVerifiedRef(a) === ref && nameKey(a.name) === nameKey(artist.name))
  if (matches.length !== 1) return artist
  const same = matches[0]
  return { ...artist, avatar_url: portraitUrl(artist.avatar_url) || portraitUrl(same.avatar_url), cover_url: artist.cover_url || same.cover_url }
}
