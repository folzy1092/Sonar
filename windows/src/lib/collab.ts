// Совместный плейлист (docs/API.md §4 «Совместные плейлисты»): участники и кто добавил трек.
// Состав ведёт сервер (`server/sonar/collab.py`): позвать друга, убрать участника, выйти — запросом, сам состав и треки
// приезжают синком (`owner`, `collaborators`, `added_by`).
import { api, type Playlist, type PlaylistMember } from './api'
import { serverApi, nick } from './server-api'

type Members = Pick<Playlist, 'owner' | 'collaborators'>

/** Совместный — когда есть хотя бы один соавтор. */
export function isCollab(p: Members): boolean {
  return p.collaborators.length > 0
}

/**
 * Кто добавил трек: участник по `username` (с аватаром), вышедший из плейлиста — только ник.
 * В обычном плейлисте и без `added_by` — null: аватар в строке не нужен.
 */
export function adderOf(p: Members, username: string | undefined): PlaylistMember | null {
  if (!username || !isCollab(p)) return null
  const known = [p.owner, ...p.collaborators].find((m) => m?.username === username)
  return known ?? { username, display_name: null, avatar_url: null }
}

/** Я — владелец (или плейлист обычный: тогда владелец тоже я). */
export function isOwner(p: Members, me: string | null | undefined): boolean {
  return !p.owner || (!!me && p.owner.username === me)
}

/** Позвать друга в свой плейлист; дальше — синк, чтобы состав приехал сразу. */
export async function invite(playlistId: string, username: string): Promise<void> {
  // только что созданный плейлист должен уже быть на сервере, иначе «Такого плейлиста нет»
  await api.syncNow().catch(() => null)
  await serverApi('POST', `playlists/${encodeURIComponent(playlistId)}/collaborators`, { username })
  await api.syncNow().catch(() => null)
}

/** Убрать участника (владелец) или выйти самому (участник) — у него плейлист пропадёт синком. */
export async function leave(playlistId: string, username: string): Promise<void> {
  await serverApi('DELETE', `playlists/${encodeURIComponent(playlistId)}/collaborators/${nick(username)}`)
  await api.syncNow().catch(() => null)
}
