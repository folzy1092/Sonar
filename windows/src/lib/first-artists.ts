import type { ArtistRef, Track } from './api'

export type ArtistSource = 'sc' | 'ym' | 'sp' | 'yt'
export const isArtistSource = (value: unknown): value is ArtistSource =>
  value === 'sc' || value === 'ym' || value === 'sp' || value === 'yt'
export interface StarterArtist { ref: string; name: string; source: ArtistSource }
export interface ArtistOption extends StarterArtist { avatar: string | null; example: string }
export interface ArtistDecision {
  status: 'legacy' | 'pending' | 'selected' | 'skipped'
  pendingService: ArtistSource | null
  connectionGeneration: number | null
  serviceGenerations: Partial<Record<ArtistSource, number>>
  artists: StarterArtist[]
}
export interface ServiceEvent { source: ArtistSource; connected: boolean; expectedGeneration: number }
export interface ServiceChange { id: string; source: ArtistSource; rev: number; serial: number }

export function serviceRevision(decision: ArtistDecision | null, queue: readonly ServiceEvent[], source: ArtistSource): number {
  return queue.reduce((rev, e) => e.source === source ? Math.max(rev, e.expectedGeneration + 1) : rev,
    decision?.serviceGenerations?.[source] ?? 0)
}

export function starterRef(ref: string, source: ArtistSource): boolean {
  const match = /^(sca|yma|spa|yta):([A-Za-z0-9_-]{1,128})$/.exec(ref)
  return Boolean(match && match[1] === source + 'a' && match[2] !== '0')
}

function option(artist: ArtistRef, source: ArtistSource, example = ''): ArtistOption | null {
  const name = artist.name.trim()
  if (!name || !starterRef(artist.ref, source)) return null
  return { ref: artist.ref, name, source, avatar: artist.avatar_url, example }
}

/** First-page track credits only. Dedup both tracks and co-credits, break ties by first appearance. */
export function starterFromLikes(tracks: readonly Track[], source: ArtistSource): ArtistOption[] {
  const byRef = new Map<string, { artist: ArtistOption; count: number }>()
  const seen = new Set<string>()
  for (const track of tracks) {
    if (seen.has(track.ref) || !track.available) continue
    seen.add(track.ref)
    for (const ref of new Map(track.artists.map((a) => [a.ref, a])).values()) {
      const match = option(ref, source, track.title)
      if (!match) continue
      const old = byRef.get(match.ref)
      if (old) old.count++
      else byRef.set(match.ref, { artist: match, count: 1 })
    }
  }
  return [...byRef.values()].sort((a, b) => b.count - a.count).slice(0, 8).map((a) => a.artist)
}

/** A free-text credit is never turned into a ref. Search result tracks only enrich or back up real artist results. */
export function searchArtistOptions(artists: readonly ArtistRef[], tracks: readonly Track[], source: ArtistSource): ArtistOption[] {
  const examples = new Map<string, string>()
  for (const track of tracks) for (const a of track.artists) if (!examples.has(a.ref)) examples.set(a.ref, track.title)
  const results = new Map<string, ArtistOption>()
  for (const a of [...artists, ...tracks.flatMap((track) => track.available ? track.artists : [])]) {
    const next = option(a, source, examples.get(a.ref))
    if (next && !results.has(next.ref)) results.set(next.ref, next)
  }
  return [...results.values()].slice(0, 16)
}

export function toggleStarter(current: readonly ArtistOption[], item: ArtistOption): ArtistOption[] {
  if (current.some((a) => a.ref === item.ref)) return current.filter((a) => a.ref !== item.ref)
  return current.length < 2 ? [...current, item] : [...current]
}

/** Keep explicit confirmed sign-in events durable; never infer one from a background status refresh. */
export function pendingEvents(raw: string | null): ServiceEvent[] {
  try {
    const value: unknown = JSON.parse(raw ?? '[]')
    if (!Array.isArray(value)) return []
    return value.filter((e): e is ServiceEvent => Boolean(e && isArtistSource(e.source) && typeof e.connected === 'boolean' && Number.isSafeInteger(e.expectedGeneration) && e.expectedGeneration >= 0)).slice(-16)
  } catch {
    return []
  }
}

export function enqueueServiceEvent(queue: readonly ServiceEvent[], event: ServiceEvent): ServiceEvent[] {
  if (queue.at(-1)?.source === event.source && queue.at(-1)?.connected === event.connected && queue.at(-1)?.expectedGeneration === event.expectedGeneration) return [...queue]
  return [...queue, event].slice(-16)
}

export function canStartArtists(decision: ArtistDecision | null, connected: readonly ArtistSource[]): boolean {
  return decision?.status === 'pending' && decision.pendingService !== null && Number.isSafeInteger(decision.connectionGeneration)
    && connected.includes(decision.pendingService)
}
