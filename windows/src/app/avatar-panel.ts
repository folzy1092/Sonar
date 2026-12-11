// Панель по клику на аватар (Э5г): друзья, сообщения, чаты, комната. Чистая логика без Svelte —
// отбор строк, точка непрочитанного на аватаре и положение панели от якоря.
import type { Friend, Member, NowFriend } from '../lib/friends-core'

/** Сколько строк в каждом разделе панели. */
export const PANEL_ROWS = 3
/** Ширина панели, px. */
export const PANEL_WIDTH = 352
/** Зазор до якоря и до края окна, px. */
export const PANEL_GAP = 8

/** Куда открывать панель от якоря: под ним, над ним, справа или слева. */
export type PanelPlacement = 'below' | 'above' | 'right' | 'left'

export interface AnchorRect {
  left: number
  right: number
  top: number
  bottom: number
}

export interface PanelPos {
  left: number
  /** Отступ сверху; null — панель держится нижним краем (`bottom`). */
  top: number | null
  /** Отступ снизу; null — панель держится верхним краем (`top`). */
  bottom: number | null
  /** Сколько высоты осталось до края окна. */
  maxHeight: number
}

/** Строка раздела «Друзья»: кто это, что играет (если играет) и в сети ли. */
export interface FriendRow {
  user: Member
  track: { title: string; artist: string } | null
  online: boolean
}

/**
 * Строки раздела «Друзья», не больше `max`: сначала те, у кого что-то играет, потом остальные друзья
 * (сначала в сети), без повторов по нику. `list` — полный список друзей, может быть ещё не загружен.
 */
export function friendRows(now: readonly NowFriend[], list: readonly Friend[] | null, max = PANEL_ROWS): FriendRow[] {
  const seen = new Set<string>()
  const playing: FriendRow[] = []
  const others: FriendRow[] = []
  for (const f of now) {
    if (seen.has(f.user.username)) continue
    seen.add(f.user.username)
    const track = f.now_playing ? { title: f.now_playing.title, artist: f.now_playing.artist } : null
    const row = { user: f.user, track, online: track !== null || f.presence?.online === true }
    ;(track ? playing : others).push(row)
  }
  for (const m of list ?? []) {
    if (seen.has(m.username)) continue
    seen.add(m.username)
    others.push({ user: m, track: null, online: false })
  }
  const onlineFirst = [...others.filter((r) => r.online), ...others.filter((r) => !r.online)]
  return [...playing, ...onlineFirst].slice(0, max)
}

/** Точка на аватаре: есть непрочитанные ЛС или приглашения в комнату (общие чаты не считаем: горели бы всегда). */
export function hasUnread(dmUnread: number, invites: number): boolean {
  return dmUnread > 0 || invites > 0
}

const clamp = (v: number, min: number, max: number) => Math.max(min, Math.min(v, max))

/**
 * Положение панели от прямоугольника якоря; якорь она не накрывает. 'below' / 'above' — под / над якорем,
 * правым краем к его правому краю. 'right' / 'left' — сбоку; по вертикали держится нижним краем к низу якоря,
 * если он в нижней половине окна, иначе верхним к верху. Не влезает сбоку — встаёт на другую сторону.
 * По горизонтали из окна не вылезает (отступ PANEL_GAP).
 */
export function panelPosition(
  rect: AnchorRect,
  placement: PanelPlacement,
  viewport: { width: number; height: number },
  width = PANEL_WIDTH,
): PanelPos {
  const maxLeft = viewport.width - width - PANEL_GAP
  if (placement === 'below' || placement === 'above') {
    const left = clamp(rect.right - width, PANEL_GAP, maxLeft)
    if (placement === 'below') {
      const top = Math.max(PANEL_GAP, rect.bottom + PANEL_GAP)
      return { left, top, bottom: null, maxHeight: Math.max(0, viewport.height - top - PANEL_GAP) }
    }
    const bottom = Math.max(PANEL_GAP, viewport.height - rect.top + PANEL_GAP)
    return { left, top: null, bottom, maxHeight: Math.max(0, viewport.height - bottom - PANEL_GAP) }
  }
  const rightX = rect.right + PANEL_GAP
  const leftX = rect.left - width - PANEL_GAP
  const roomRight = rightX <= maxLeft
  const roomLeft = leftX >= PANEL_GAP
  const toRight = placement === 'right' ? roomRight || !roomLeft : !roomLeft && roomRight
  const left = clamp(toRight ? rightX : leftX, PANEL_GAP, maxLeft)
  if ((rect.top + rect.bottom) / 2 > viewport.height / 2) {
    const bottom = Math.max(PANEL_GAP, viewport.height - rect.bottom)
    return { left, top: null, bottom, maxHeight: Math.max(0, viewport.height - bottom - PANEL_GAP) }
  }
  const top = Math.max(PANEL_GAP, rect.top)
  return { left, top, bottom: null, maxHeight: Math.max(0, viewport.height - top - PANEL_GAP) }
}

/** Время последнего сообщения: сегодня — часы и минуты, раньше — день и месяц; формат — по языку Sonar. */
export function stamp(ms: number, now = Date.now(), locale?: string): string {
  const d = new Date(ms)
  const today = new Date(now)
  if (d.toDateString() === today.toDateString()) return d.toLocaleTimeString(locale, { hour: '2-digit', minute: '2-digit' })
  return d.toLocaleDateString(locale, { day: 'numeric', month: 'short' })
}
