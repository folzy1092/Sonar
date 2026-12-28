// Друзья на ПК (API.md «Друзья»): чистая часть — разбор ответов сервера, кнопка отношения, позиция трека друга.
// Сеть и состояние — `friends.svelte.ts`. iPhone — `ios/Sonar/Core/Account/Friends.swift`, **правила в обоих местах**.
import { verifiedServerArtist, type PublicProfile, type PublicTrack } from './public-profile'
import { lookFromServer, type ProfileLook } from './profile-look'

export interface Member {
  username: string
  display_name: string
  avatar_url: string | null
}
export interface Friend extends Member {
  since: number
}
export interface FriendRequest {
  id: string
  user: Member
  created_at: number
}
export type Relation = 'none' | 'pending_out' | 'pending_in' | 'friend' | 'self' | 'blocked'
export interface RelationInfo {
  relation: Relation
  request_id: string | null
  mutual: number | null
  can_request?: boolean
}
export interface NowFriend {
  user: Member
  now_playing: (PublicTrack & { position_ms: number; updated_at: number }) | null
  presence: { online: boolean; seen_at: number } | null
  device: 'windows' | 'macos' | 'ios' | 'android' | null
}

/** Что делает кнопка отношения в профиле: подпись, действие, можно ли нажать. */
export interface RelationButton {
  label: string
  action: 'send' | 'cancel' | 'accept' | 'remove' | 'unblock' | null
  primary: boolean
}

export function relationButton(r: RelationInfo | null): RelationButton | null {
  if (!r || r.relation === 'self') return null
  switch (r.relation) {
    case 'none':
      return r.can_request === false
        ? { label: 'Не принимает заявки', action: null, primary: false }
        : { label: 'Добавить в друзья', action: 'send', primary: true }
    case 'pending_out':
      return { label: 'Запрос отправлен', action: 'cancel', primary: false }
    case 'pending_in':
      return { label: 'Принять заявку', action: 'accept', primary: true }
    case 'friend':
      return { label: 'В друзьях', action: 'remove', primary: false }
    case 'blocked':
      return { label: 'Разблокировать', action: 'unblock', primary: false }
  }
}

/** Ответ сервера `PublicProfile` (разделы бывают `null`) → форма предпросмотра ПК (`lib/public-profile.ts`). */
export type ServerProfile = PublicProfile & {
  last_played: PublicTrack | null
  top_tracks: PublicTrack[]
  listening_rhythm: number[]
  now: number | null
  friends: { count: number; users: Member[] } | null
  mutual: number | null
  private: string[]
  look: ProfileLook | null
}

function trackCard(item: unknown): item is PublicTrack {
  if (!item || typeof item !== 'object') return false
  const t = item as Record<string, unknown>
  return typeof t.ref === 'string' && !!t.ref && typeof t.title === 'string' && typeof t.artist === 'string'
}

export function fromServerProfile(raw: Record<string, unknown>): ServerProfile {
  const last = (raw.last_played as {track?: unknown} | null)?.track
  const likes = raw.likes as { count: number; tracks: PublicTrack[] } | null
  const np = raw.now_playing as PublicTrack | null
  return {
    username: (raw.username as string) ?? null,
    display_name: (raw.display_name as string) ?? '',
    number: (raw.number as number) ?? null,
    avatar_url: (raw.avatar_url as string) ?? null,
    created_at: (raw.created_at as number) ?? null,
    now_playing: np ?? null,
    now: typeof raw.now === 'number' && Number.isFinite(new Date(raw.now).valueOf()) ? raw.now : null,
    last_played: trackCard(last) ? last : null,
    top_tracks: Array.isArray(raw.top_tracks) ? raw.top_tracks.filter(trackCard).slice(0, 5) : [],
    listening_rhythm: Array.isArray(raw.listening_rhythm)
      ? raw.listening_rhythm.slice(-30).map(m => Number.isFinite(m) && m > 0 ? Math.round(m) : 0)
      : [],
    stats: (raw.stats as PublicProfile['stats']) ?? null,
    top_artists: Array.isArray(raw.top_artists) ? raw.top_artists.map(verifiedServerArtist) : [],
    likes: likes ?? { count: 0, tracks: [] },
    playlists: (raw.playlists as PublicProfile['playlists']) ?? [],
    playlist_count: (raw.playlist_count as number) ?? 0,
    deep: raw.deep === true,
    friends: (raw.friends as { count: number; users: Member[] } | null) ?? null,
    mutual: (raw.mutual as number | null) ?? null,
    private: Array.isArray(raw.private) ? (raw.private as string[]) : [],
    look: lookFromServer(raw.look, raw.showcase),
  }
}

/** Позиция трека друга сейчас: снимок `position_ms` на `updated_at` по часам сервера + сколько прошло с тех пор
 *  (`serverNow` — часы сервера в момент ответа, `elapsed` — сколько прошло у нас с ответа). Не больше длины трека. */
export function livePosition(np: { position_ms: number; updated_at: number; duration_ms?: number | null }, serverNow: number, elapsed = 0): number {
  const at = np.position_ms + Math.max(0, serverNow - np.updated_at) + Math.max(0, elapsed)
  return np.duration_ms ? Math.min(at, np.duration_ms) : at
}

/** Ник из ввода: без «@» и пробелов, нижний регистр. */
export const cleanNick = (s: string) => s.trim().replace(/^@/, '').toLowerCase()
