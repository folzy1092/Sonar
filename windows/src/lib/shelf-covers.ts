import { COLLAGE_SIZE, distinctCoverSources, keysOf, type CoverSource } from './covers'
import { hamming, LOOKAHEAD, SAME_MAX_BITS } from './cover-hash'

/** Curate only the covers of already selected tracks. Each card keeps its original order, size and playback. */
export function shelfCollages(rows: readonly (readonly CoverSource[])[], hashOf: (url: string) => string | null = () => null): string[][] {
  const usedKeys = new Set<string>()
  const usedHashes: string[] = []
  const same = (hash: string | null, seen: readonly string[]) => !!hash && !/^0+$/.test(hash) && seen.some(h => hamming(h, hash) <= SAME_MAX_BITS)
  return rows.map(tracks => {
    const candidates = distinctCoverSources(tracks, LOOKAHEAD).map(track => {
      const url = track.cover_url!
      return { url, keys: keysOf(track, url), hash: hashOf(url) }
    })
    const novel = (c: typeof candidates[number]) => !c.keys.some(k => usedKeys.has(k)) && !same(c.hash, usedHashes)
    // Stable preference, not exclusion. A rare catalog can still use the same picture on another card.
    const ordered = [...candidates.filter(novel), ...candidates.filter(c => !novel(c))]
    const selected: typeof candidates = []
    const hashes: string[] = []
    for (const candidate of ordered) {
      if (same(candidate.hash, hashes)) continue
      selected.push(candidate)
      if (candidate.hash && !/^0+$/.test(candidate.hash)) hashes.push(candidate.hash)
      if (selected.length === COLLAGE_SIZE) break
    }
    const visible = selected.length === COLLAGE_SIZE ? selected : selected.slice(0, 1)
    for (const c of visible) {
      c.keys.forEach(k => usedKeys.add(k))
      if (c.hash && !/^0+$/.test(c.hash)) usedHashes.push(c.hash)
    }
    return visible.map(c => c.url)
  })
}
