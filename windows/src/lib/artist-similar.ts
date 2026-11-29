// «Похожие» у исполнителя (IOS_COMPACT §4, В7): сначала те, с кем у него есть общие треки в твоей музыке (рёбра карты
// исполнителей `artist_graph`, сильные первыми), потом похожие от сервиса (`artist_similar`: Яндекс, SoundCloud).
// Без повторов и без самого исполнителя. **Правило менять в обоих местах** (iPhone — `SimilarArtists`,
// `ios/Sonar/Core/Library/ArtistPageCore.swift`).
import type { Artist } from './api'
import type { Neighbor } from './artist-map/api'

export const SIMILAR_LIMIT = 20

/** Ключ имени — как `parse::key` Rust: буквы и цифры в нижнем регистре. */
export function artistKey(name: string): string {
  return name.toLowerCase().replace(/[^\p{L}\p{N}]/gu, '')
}

/** Соседи по карте (`artist_neighbors`, сильные первыми) → исполнители: только со ссылкой на сервис; ссылка — того же
 *  сервиса, что исполнитель, если есть. */
export function neighborArtists(list: readonly Neighbor[], artistRef: string): Artist[] {
  const prefix = artistRef.slice(0, artistRef.indexOf(':') + 1)
  return list.flatMap((n) => {
    if (!n.refs?.length) return []
    const ref = n.refs.find((r) => prefix && r.startsWith(prefix)) ?? n.refs[0]
    return [{ ref, name: n.name, avatar_url: n.avatar_url ?? null, followers: null, url: null }]
  })
}

export function mergeSimilar(own: readonly Artist[], service: readonly Artist[], artistRef: string, limit = SIMILAR_LIMIT): Artist[] {
  const seen = new Set<string>([artistRef])
  const names = new Set<string>()
  const out: Artist[] = []
  for (const a of [...own, ...service]) {
    const key = artistKey(a.name)
    if (seen.has(a.ref) || (key && names.has(key))) continue
    seen.add(a.ref)
    if (key) names.add(key)
    out.push(a)
    if (out.length >= limit) break
  }
  return out
}
