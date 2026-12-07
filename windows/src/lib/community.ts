// «Сообщество» (COMMUNITY Э3): разбор ответов `/api/community/*` и правила таблицы «Слушатели» — без Svelte, с тестами.
// Порт для iPhone — `ios/Sonar/Core/Community/CommunityCore.swift` (правила менять в обоих местах); стиль ника
// слушателя (`user.nick`) iPhone пока не рисует — только ПК и сайт.

import { readNickStyle, type NickStyle } from './profile-look'

export type Period = 'week' | 'month' | 'all'
export type Scope = 'friends' | 'all'
export const PERIODS: Period[] = ['week', 'month', 'all']
export const SCOPES: Scope[] = ['friends', 'all']
export const TOP = 10
export const TOP_MORE = 50

export interface ListenerUser {
  username: string
  display_name: string
  avatar_url: string | null
  deep: boolean
  /** Стиль ника хозяина (`profile.*`); null — обычный ник. */
  nick: NickStyle | null
}
export interface ListenerRow {
  pos: number
  user: ListenerUser
  hours: number
  plays: number
}
export interface Listeners {
  period: Period
  scope: Scope
  updated_at: number
  items: ListenerRow[]
  me: { pos: number; hours: number; plays: number } | null
}
export interface SharedPlaylist {
  code: string
  kind: 'playlist' | 'album'
  title: string
  owner: { username: string; display_name: string; avatar_url: string | null } | null
  track_count: number
  covers: string[]
  opens: number
  saves: number
}

const num = (v: unknown, d = 0) => (typeof v === 'number' && Number.isFinite(v) ? v : d)
const str = (v: unknown) => (typeof v === 'string' ? v : '')

function user(v: unknown): ListenerUser | null {
  if (!v || typeof v !== 'object') return null
  const u = v as Record<string, unknown>
  const username = str(u.username)
  if (!username) return null
  return { username, display_name: str(u.display_name) || username, avatar_url: str(u.avatar_url) || null, deep: u.deep === true, nick: readNickStyle(u.nick) }
}

/** Ответ `GET /community/listeners` → строки; мусорные строки отбрасываются, места — как прислал сервер. */
export function parseListeners(raw: unknown): Listeners | null {
  if (!raw || typeof raw !== 'object') return null
  const r = raw as Record<string, unknown>
  const items: ListenerRow[] = []
  for (const it of Array.isArray(r.items) ? r.items : []) {
    const o = it as Record<string, unknown>
    const u = user(o?.user)
    if (!u) continue
    items.push({ pos: num(o.pos, items.length + 1), user: u, hours: num(o.hours), plays: num(o.plays) })
  }
  const me = r.me && typeof r.me === 'object' ? (r.me as Record<string, unknown>) : null
  return {
    period: PERIODS.includes(r.period as Period) ? (r.period as Period) : 'week',
    scope: SCOPES.includes(r.scope as Scope) ? (r.scope as Scope) : 'all',
    updated_at: num(r.updated_at),
    items,
    me: me ? { pos: num(me.pos), hours: num(me.hours), plays: num(me.plays) } : null,
  }
}

/** Ответ `GET /community/playlists` → карточки (без кода — мимо). */
export function parsePlaylists(raw: unknown): SharedPlaylist[] {
  const items = raw && typeof raw === 'object' ? (raw as Record<string, unknown>).items : null
  const out: SharedPlaylist[] = []
  for (const it of Array.isArray(items) ? items : []) {
    const o = it as Record<string, unknown>
    const code = str(o?.code)
    if (!code) continue
    const owner = user(o.owner)
    out.push({
      code,
      kind: o.kind === 'album' ? 'album' : 'playlist',
      title: str(o.title) || code,
      owner: owner ? { username: owner.username, display_name: owner.display_name, avatar_url: owner.avatar_url } : null,
      track_count: num(o.track_count),
      covers: (Array.isArray(o.covers) ? o.covers : []).filter((c): c is string => typeof c === 'string').slice(0, 4),
      opens: num(o.opens),
      saves: num(o.saves),
    })
  }
  return out
}

/** Своя строка внизу таблицы: показываем, если я есть за период и меня нет среди видимых строк. */
export function ownFooter(l: Listeners, me: string, shown: number): Listeners['me'] {
  if (!l.me) return null
  const visible = l.items.slice(0, shown)
  return visible.some((r) => r.user.username === me) ? null : l.me
}

/** Доля полосы строки: часы относительно лидера (лидер — полная). */
export function share(hours: number, top: number): number {
  return top > 0 ? Math.max(0, Math.min(1, hours / top)) : 0
}

/** Часы: «12,5 ч» для дробных до 100, целые — дальше; меньше 0,1 — «< 0,1 ч». */
export function hoursLabel(hours: number, locale: string): string {
  if (hours > 0 && hours < 0.1) return `< ${(0.1).toLocaleString(locale)}`
  const digits = hours < 100 ? 1 : 0
  return hours.toLocaleString(locale, { minimumFractionDigits: 0, maximumFractionDigits: digits })
}
