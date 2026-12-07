// «Поделиться» плейлистом или альбомом (docs/PACK_2.md §7, API.md «Ссылки»): снимок до 200 треков →
// `POST /api/share` с `kind` → ссылка `try-sonar.ru/p/<код>`. Открыть чужую ссылку можно вставкой в поиск
// или в «Вставить ссылку» медиатеки (на ПК нет обработчика `sonar://` в системе) — снимок с сервера
// (`GET /api/share/p/<код>`) превращается обратно в треки, «Сохранить к себе» — импорт копии.
import type { Track } from './api'
import { clip, isShareService, validCover, validId } from './share-link'

export const LIST_TRACKS_MAX = 200
const SITE = 'https://try-sonar.ru'
const MAX_DURATION_MS = 6 * 3600 * 1000

export type ListKind = 'playlist' | 'album'

export interface ListShareTrack {
  ref: string
  title: string
  artist: string
  duration_ms?: number
  cover_url?: string
}

export interface ListShareBody {
  kind: ListKind
  name: string
  artist?: string
  cover?: string
  total?: number
  /** Только у своего плейлиста Sonar: `pl:<id>` — сервер по нему отдаёт ту же ссылку и перезаписывает состав. */
  source?: string
  tracks: ListShareTrack[]
}

/** То, что отдаёт сервер: снимок + ник автора (`by`) от сервера. */
export interface ListSnapshot extends ListShareBody {
  by?: string
}

const SOURCE_MAX = 80
const SOURCE_PREFIX = 'pl:'
const SOURCE_RE = /^[A-Za-z0-9:_-]+$/

/** `pl:<id>` для сервера (символы `[A-Za-z0-9:_-]`, до 80); id с чужими символами или слишком длинный — null:
 *  чистить такой id нельзя, два разных плейлиста слились бы в одну живую ссылку. */
export function listShareSource(id: unknown): string | null {
  if (typeof id !== 'string') return null
  const source = SOURCE_PREFIX + id
  return id && source.length <= SOURCE_MAX && SOURCE_RE.test(source) ? source : null
}

const text = (v: unknown) => (typeof v === 'string' ? clip(v) : '')

/** Один трек — одна строка: повтор того же ref выпадает, первый остаётся (как сервер). */
function uniqueRefs<T extends { ref: string }>(list: T[]): T[] {
  const seen = new Set<string>()
  return list.filter((x) => !seen.has(x.ref) && !!seen.add(x.ref))
}

function shareRef(ref: unknown): string | null {
  if (typeof ref !== 'string') return null
  const cut = ref.indexOf(':')
  if (cut < 1) return null
  const service = ref.slice(0, cut)
  const id = ref.slice(cut + 1)
  return isShareService(service) && validId(service, id) ? `${service}:${id}` : null
}

function shareTrack(raw: unknown): ListShareTrack | null {
  if (!raw || typeof raw !== 'object') return null
  const r = raw as Record<string, unknown>
  const ref = shareRef(r.ref)
  const title = text(r.title)
  if (!ref || !title) return null
  const ms = r.duration_ms
  return {
    ref,
    title,
    artist: text(r.artist),
    ...(typeof ms === 'number' && ms > 0 && ms < MAX_DURATION_MS ? { duration_ms: Math.round(ms) } : {}),
    ...(validCover(r.cover_url) ? { cover_url: r.cover_url } : {}),
  }
}

/** Тело для `POST /api/share`: `playlistId` — id своего плейлиста Sonar (не альбом, не Любимые, не чужой): по нему
 *  ссылка остаётся живой. Только треки сервисов, которые умеет страница трека (локальные файлы и прочее —
 *  мимо), первые 200, `total` — если было больше. Делиться нечем — null. */
export function listShareBody(
  kind: ListKind,
  name: string,
  tracks: readonly Track[],
  extra: { artist?: string | null; cover?: string | null; playlistId?: string | null } = {},
): ListShareBody | null {
  const good = uniqueRefs(tracks.map(shareTrack).filter((t): t is ListShareTrack => t !== null))
  const title = text(name)
  if (!title || !good.length) return null
  const artist = text(extra.artist)
  const source = kind === 'playlist' ? listShareSource(extra.playlistId) : null
  return {
    kind,
    name: title,
    ...(source ? { source } : {}),
    ...(artist ? { artist } : {}),
    ...(validCover(extra.cover) ? { cover: extra.cover } : {}),
    ...(good.length > LIST_TRACKS_MAX ? { total: good.length } : {}),
    tracks: good.slice(0, LIST_TRACKS_MAX),
  }
}

export function listShareUrl(code: string, lang = 'ru', site = SITE): string {
  return `${site}${lang === 'ru' ? '' : `/${lang}`}/p/${code}`
}

const LINK_RE = /^(?:(?:https?:\/\/)?(?:www\.)?try-sonar\.ru(?:\/[a-z]{2})?\/p\/|sonar:\/\/playlist\/)([0-9A-Za-z]{7})\/?(?:[?#].*)?$/

/** Код из ссылки `try-sonar.ru[/язык]/p/<код>` или `sonar://playlist/<код>`; иначе null. */
export function listShareCode(input: string): string | null {
  return LINK_RE.exec(input.trim())?.[1] ?? null
}

/** Ответ сервера → чистый снимок (сервер мог поменяться — не доверяем форме). */
export function parseSnapshot(raw: unknown): ListSnapshot | null {
  if (!raw || typeof raw !== 'object') return null
  const r = raw as Record<string, unknown>
  if (r.kind !== 'playlist' && r.kind !== 'album') return null
  const name = text(r.name)
  const items = Array.isArray(r.tracks) ? r.tracks : []
  const tracks = uniqueRefs(
    items
      .slice(0, LIST_TRACKS_MAX * 2)
      .map(shareTrack)
      .filter((t): t is ListShareTrack => t !== null),
  ).slice(0, LIST_TRACKS_MAX)
  if (!name || !tracks.length) return null
  const artist = text(r.artist)
  const by = typeof r.by === 'string' && /^[A-Za-z0-9_.]{3,32}$/.test(r.by) ? r.by : undefined
  const total = typeof r.total === 'number' && Number.isInteger(r.total) && r.total > tracks.length ? r.total : undefined
  return {
    kind: r.kind,
    name,
    tracks,
    ...(artist ? { artist } : {}),
    ...(validCover(r.cover) ? { cover: r.cover } : {}),
    ...(total ? { total } : {}),
    ...(by ? { by } : {}),
  }
}

/** Строки снимка → полные треки приложения (для плеера и импорта). */
export function snapshotTracks(snap: ListSnapshot): Track[] {
  return snap.tracks.map((t) => ({
    ref: t.ref,
    title: t.title,
    artist: t.artist,
    artists: [],
    album: null,
    duration_ms: t.duration_ms ?? 0,
    cover_url: t.cover_url ?? null,
    url: null,
    explicit: false,
    available: true,
  }))
}

/** Откуда пришёл импорт: по нему второе «Сохранить к себе» дописывает тот же плейлист, а не плодит копию. */
export const listSource = (code: string) => `sonar:p/${code}`
