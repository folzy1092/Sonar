// Страница плейлиста или альбома `/p/<код>` (docs/PACK_2.md §7): снимок с сервера (`GET /api/share/p/<код>`) →
// чистые данные, ссылки строк на `/t/#…`, коллаж шапки. Разметку и сеть делает `scripts/list.ts`.
import { clip, isShareService, pickPlay, shareUrl, validCover, validId, type ShareData, type ShareService } from './share-link'

export const LIST_CODE_RE = /^(?:\/[a-z]{2})?\/p\/([0-9A-Za-z]{7})\/?$/
const BY_RE = /^[A-Za-z0-9_.]{3,32}$/
const TRACKS_MAX = 200

/** Только явный отказ сервера. Обычный 404 ничего не говорит о существовании подборки. */
export function listFailure(status: number, body: unknown): 'closed' | 'expired' | 'deleted' | 'missing' | 'retry' {
  const error = body && typeof body === 'object' && 'error' in body ? body.error : null
  const code = error && typeof error === 'object' && 'code' in error ? error.code : null
  if (status === 403 && code === 'share_closed') return 'closed'
  if (status === 410 && code === 'share_expired') return 'expired'
  if (status === 404 && code === 'share_deleted') return 'deleted'
  return [400, 401, 403, 404, 410].includes(status) ? 'missing' : 'retry'
}

export type ListKind = 'playlist' | 'album'

export interface ListTrack {
  readonly service: ShareService
  readonly id: string
  readonly title: string
  readonly artist: string
  /** Длительность, с. */
  readonly duration?: number
  readonly cover?: string
}

export interface ListSnapshot {
  readonly kind: ListKind
  readonly name: string
  readonly artist?: string
  readonly cover?: string
  /** Сколько треков в плейлисте всего (в снимке — до 200). */
  readonly total: number
  readonly tracks: readonly ListTrack[]
  readonly by?: string
}

/** Код из пути `/p/<код>` или `/<язык>/p/<код>`. */
export function listCode(pathname: string): string | null {
  return LIST_CODE_RE.exec(pathname)?.[1] ?? null
}

const text = (v: unknown) => (typeof v === 'string' ? clip(v) : '')

function track(raw: unknown): ListTrack | null {
  if (!raw || typeof raw !== 'object') return null
  const r = raw as Record<string, unknown>
  if (typeof r.ref !== 'string') return null
  const cut = r.ref.indexOf(':')
  const service = r.ref.slice(0, cut)
  const id = r.ref.slice(cut + 1)
  const title = text(r.title)
  if (cut < 1 || !isShareService(service) || !validId(service, id) || !title) return null
  const ms = r.duration_ms
  const duration = typeof ms === 'number' && ms > 0 && ms < 6 * 3600 * 1000 ? Math.round(ms / 1000) : undefined
  return {
    service,
    id,
    title,
    artist: text(r.artist),
    ...(duration ? { duration } : {}),
    ...(validCover(r.cover_url) ? { cover: r.cover_url } : {}),
  }
}

/** Ответ сервера → снимок; битое — null (страница покажет «Ссылка не открылась»). */
export function parseList(raw: unknown): ListSnapshot | null {
  if (!raw || typeof raw !== 'object') return null
  const r = raw as Record<string, unknown>
  if (r.v !== 1 || (r.kind !== 'playlist' && r.kind !== 'album')) return null
  const name = text(r.name)
  const list = Array.isArray(r.tracks) ? r.tracks.slice(0, TRACKS_MAX * 2) : []
  // как приложение и сервер: повтор того же трека выпадает, первый остаётся
  const seen = new Set<string>()
  const tracks = list
    .map(track)
    .filter((t): t is ListTrack => t !== null && !seen.has(`${t.service}:${t.id}`) && !!seen.add(`${t.service}:${t.id}`))
    .slice(0, TRACKS_MAX)
  if (!name || !tracks.length) return null
  const total = typeof r.total === 'number' && Number.isInteger(r.total) && r.total > tracks.length ? r.total : tracks.length
  const artist = text(r.artist)
  return {
    kind: r.kind,
    name,
    total,
    tracks,
    ...(artist ? { artist } : {}),
    ...(validCover(r.cover) ? { cover: r.cover } : {}),
    ...(typeof r.by === 'string' && BY_RE.test(r.by) ? { by: r.by } : {}),
  }
}

/** Трек снимка → данные страницы трека. Играет ли SoundCloud целиком — не знаем: не обещаем полное воспроизведение. */
export function trackShare(t: ListTrack, by?: string): ShareData {
  const ids = { [t.service]: t.id } as ShareData['ids']
  const play = pickPlay(ids, false)
  return {
    t: t.title,
    a: t.artist,
    src: t.service,
    ids,
    ...(t.duration ? { d: t.duration } : {}),
    ...(t.cover ? { c: t.cover } : {}),
    ...(play ? { play } : {}),
    ...(by ? { by } : {}),
  }
}

/** Ссылка строки — на страницу трека этого же сайта (относительная). */
export function trackHref(t: ListTrack, lang: string, by?: string, code?: string): string {
  if (code && /^[0-9A-Za-z]{7}$/.test(code) && validId(t.service, t.id)) {
    return `/${lang === 'ru' ? '' : lang + '/'}t/${code}/${t.service}:${t.id}`
  }
  return shareUrl(trackShare(t, by), lang, '')
}

/** Шапка: своя обложка, иначе коллаж из четырёх разных обложек треков, меньше четырёх — первая. */
export function collage(s: Pick<ListSnapshot, 'cover' | 'tracks'>): string[] {
  if (s.cover) return [s.cover]
  const uniq = [...new Set(s.tracks.map((t) => t.cover).filter((c): c is string => !!c))]
  return uniq.length >= 4 ? uniq.slice(0, 4) : uniq.slice(0, 1)
}

/** Ссылка «Открыть в Sonar»: приложение берёт снимок по коду и предлагает сохранить копию. */
export const listAppLink = (code: string) => `sonar://playlist/${code}`
