import type { RoomTrackDisplay, Track } from '../api'
import { t } from '../i18n.svelte'
import { parseRef } from '../services'
import { validCover } from '../share-link'

export const ROOM_DISPLAY_CHUNK = 12
export const roomYtRef = (ref: string) => ref.length === 14 && /^yt:[A-Za-z0-9_-]{11}$/.test(ref)

function text(value: unknown): string {
  if (typeof value !== 'string' || value.length > 4096 || /[\u0000-\u0008\u000e-\u001f\u007f-\u009f\u202a-\u202e\u2066-\u2069]/.test(value)) return ''
  return Array.from(value.replace(/\s+/g, ' ').trim()).slice(0, 160).join('')
}
function name(ref: string, value: unknown): string {
  const title = text(value)
  return title !== ref && title !== ref.slice(ref.indexOf(':') + 1) && !parseRef(title) ? title : ''
}
function duration(value: unknown): number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0 && value <= 86_400_000 ? value : 0
}
function cover(value: unknown): string | null {
  if (validCover(value)) return value
  // Existing Sonar cover proxy also permits this exact YouTube CDN.
  if (typeof value !== 'string' || value.length > 400) return null
  try {
    const u = new URL(value)
    return u.protocol === 'https:' && u.hostname === 'yt3.ggpht.com' && !u.username && !u.password && !u.port ? value : null
  } catch { return null }
}
export function localRoomTitle(ref: string, track: Track | undefined): string {
  return track?.ref === ref ? name(ref, track.title) : ''
}

export function checkedRoomDisplay(ref: string, input: unknown): RoomTrackDisplay | null {
  if (!roomYtRef(ref) || typeof input !== 'object' || input === null) return null
  const row = input as Partial<RoomTrackDisplay>
  if (row.ref !== ref) return null
  const title = name(ref, row.title)
  if (!title) return null
  return { ref, title, artist: text(row.artist), duration_ms: duration(row.duration_ms), cover_url: cover(row.cover_url) }
}

/** Display metadata only: it is not a playable Track and cannot authorize a stream. */
export function roomTrackCard(ref: string, local?: Track, guest?: RoomTrackDisplay) {
  const track = local?.ref === ref ? local : undefined
  const remote = checkedRoomDisplay(ref, guest)
  const title = localRoomTitle(ref, track) || remote?.title || ''
  const service = parseRef(ref)?.service.name
  return {
    known: !!title,
    title: title || t('Неизвестный трек'),
    artist: title ? name(ref, track?.artist) || name(ref, remote?.artist) || service || '' : [service, t('Нет данных')].filter(Boolean).join(' · '),
    durationMs: duration(track?.duration_ms) || remote?.duration_ms || 0,
    cover: title ? cover(track?.cover_url) || remote?.cover_url || null : null,
  }
}
