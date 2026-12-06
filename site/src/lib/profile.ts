// Публичный профиль `/@username` с сервера (`GET /public/users/{username}`, API.md §1 `PublicProfile`).
// Сервер отдаёт только открытые гостю разделы; пустой раздел — `null`, скрытый — `null` и имя в `private`.
// Разбор недоверчивый: кривое поле — раздел пропадает, страница не ломается.

import { normalizeUsername } from './plans'
import { encodeShare, isShareService, validCover, validId, type ShareData } from './share-link'

export const SECTIONS = ['now_playing', 'stats', 'likes', 'playlists'] as const
export type Section = (typeof SECTIONS)[number]

export interface PublicTrack {
  readonly ref: string
  readonly title: string
  readonly artist: string
  readonly coverUrl: string | null
  readonly durationMs: number | null
}

/** «Сейчас слушает»: позиция на момент снимка `updatedAt` (часы сервера) — дальше досчитывает страница. */
export interface LiveTrack extends PublicTrack {
  readonly positionMs: number
  readonly updatedAt: number
}

export interface LastPlayed {
  readonly track: PublicTrack
  /** Когда плеер последний раз о нём сообщал (часы сервера, мс). */
  readonly at: number
}

export interface ProfileStats {
  readonly plays: number
  readonly totalMs: number
  readonly tracks: number
  readonly artists: number
  readonly streakDays: number
}

export interface TopArtist {
  readonly name: string
  readonly plays: number
  /** Обложка его самого слушаемого трека. */
  readonly coverUrl: string | null
  /** `sca:…` / `yma:…` из открытых карточек (API.md §1 `top_artists[].ref`); нет — null, ссылка тогда ведёт на поиск. */
  readonly ref: string | null
}

export interface PublicPlaylist {
  readonly id: string
  readonly name: string
  readonly trackCount: number
  readonly durationMs: number
  readonly covers: readonly string[]
}

export interface ShowcaseItem {
  readonly kind: string
  readonly ref: string
  readonly title: string
  readonly subtitle: string
  readonly coverUrl: string | null
}

export interface PublicProfile {
  readonly username: string
  readonly displayName: string
  readonly number: number | null
  readonly createdAt: number | null
  readonly avatarUrl: string | null
  /** Часы сервера на момент ответа, мс: от них считаются позиция трека и «2 часа назад». */
  readonly now: number
  readonly nowPlaying: LiveTrack | null
  readonly lastPlayed: LastPlayed | null
  readonly stats: ProfileStats | null
  readonly topArtists: readonly TopArtist[]
  readonly likes: { readonly count: number; readonly tracks: readonly PublicTrack[] } | null
  readonly playlists: readonly PublicPlaylist[] | null
  readonly playlistCount: number
  readonly showcase: readonly ShowcaseItem[]
  /** Друзья (до 8, свежие сверху) и сколько всего; скрыто приватностью или пусто — null (SITE_PROFILE §3). */
  readonly friends: { readonly count: number; readonly users: readonly ProfileFriend[] } | null
  /** Минуты музыки по дням за 30 дней (старые первыми) — только при открытой статистике (COMMUNITY Э5). */
  readonly rhythm: readonly number[] | null
  /** Топ треков за неделю с числом прослушиваний, до 5. */
  readonly topTracks: readonly RankedTrack[]
  /** Идёт подписка Sonar Deep — значок в шапке. */
  readonly deep: boolean
  /** Вид шапки как у хозяина (`look`, API.md §1): цвет и эффект ника, статус, «о себе», ссылки, фон; нет — null. */
  readonly look: ProfileLook | null
  readonly private: readonly Section[]
}

/** Цвета профиля — те же ключи, что `PROFILE_COLORS` ПК и `profile_look.COLORS` сервера (**списки менять везде**). */
export const PROFILE_COLORS: Readonly<Record<string, string>> = {
  red: '#ff5a5f',
  orange: '#ff9f43',
  yellow: '#ffd23f',
  lime: '#a3e635',
  green: '#2ecc71',
  teal: '#22d3c5',
  blue: '#4c8dff',
  violet: '#8b5cf6',
  pink: '#f472b6',
  white: '#f4f4f5',
}
export const NICK_EFFECTS = ['none', 'shimmer', 'neon', 'cartoon', 'highlight', '3d', 'retro'] as const
export type NickEffect = (typeof NICK_EFFECTS)[number]
export const LINK_KINDS = ['telegram', 'discord', 'site'] as const
export type LinkKind = (typeof LINK_KINDS)[number]

export interface ProfileLink {
  readonly kind: LinkKind
  readonly url: string
}

export interface ProfileLook {
  /** Цвет ника, `#rrggbb`; не задан — null. */
  readonly color: string | null
  /** Второй цвет — градиент ника. */
  readonly color2: string | null
  readonly effect: NickEffect
  readonly status: string
  readonly bio: string
  readonly links: readonly ProfileLink[]
  readonly bannerUrl: string | null
  readonly backgroundUrl: string | null
}

export interface RankedTrack extends PublicTrack {
  readonly plays: number
}

export interface ProfileFriend {
  readonly username: string
  readonly displayName: string
  readonly avatarUrl: string | null
}

/** Ник друга — только допустимые знаки (логин сервера), иначе ссылку на профиль не строим. */
const NICK_RE = /^[a-z0-9_.]{3,32}$/

/** Ввод в поиске ника на 404 → ник для `/@…`: без `@`, пробелов и ссылки целиком; не похоже на ник — null. */
export function nickFromInput(raw: string): string | null {
  // те же правила, что у адреса `/@ник` (`route.ts`), — иначе поиск отправил бы туда, где ник не разберут
  return normalizeUsername(raw.trim().replace(/^.*\/@/, '').replace(/[/?#].*$/, '')) || null
}

function friendsBlock(v: unknown): PublicProfile['friends'] {
  if (!isObj(v) || !count(v.count)) return null
  const users = compact(
    list(v.users).map((u) => {
      if (!isObj(u) || !NICK_RE.test(text(u.username))) return null
      return { username: text(u.username), displayName: text(u.display_name) || text(u.username), avatarUrl: safeImage(u.avatar_url) }
    }),
  ).slice(0, 8)
  return { count: count(v.count), users }
}

export type ProfileResult =
  | { readonly kind: 'found'; readonly profile: PublicProfile }
  | { readonly kind: 'missing' }
  | { readonly kind: 'error' }

type Obj = Record<string, unknown>

const isObj = (v: unknown): v is Obj => !!v && typeof v === 'object' && !Array.isArray(v)
const text = (v: unknown): string => (typeof v === 'string' ? v.trim() : '')
const count = (v: unknown): number => (typeof v === 'number' && Number.isFinite(v) && v > 0 ? Math.floor(v) : 0)
const list = (v: unknown): unknown[] => (Array.isArray(v) ? v : [])
const compact = <T>(items: readonly (T | null)[]): T[] => items.filter((x): x is T => x !== null)

/** Картинка только по https — `javascript:`, `data:` и прочее не рисуем (CSP их бы и так не пустил). */
export function safeImage(v: unknown): string | null {
  const url = text(v)
  return /^https:\/\/[^\s"'<>]+$/i.test(url) ? url : null
}

function track(v: unknown): PublicTrack | null {
  if (!isObj(v) || !text(v.title)) return null
  return {
    ref: text(v.ref),
    title: text(v.title),
    artist: text(v.artist),
    coverUrl: safeImage(v.cover_url),
    durationMs: count(v.duration_ms) || null,
  }
}

function liveTrack(v: unknown): LiveTrack | null {
  const t = track(v)
  if (!t || !isObj(v)) return null
  return { ...t, positionMs: count(v.position_ms), updatedAt: count(v.updated_at) }
}

function lastPlayed(v: unknown): LastPlayed | null {
  const t = isObj(v) ? track(v.track) : null
  return t && isObj(v) && count(v.at) ? { track: t, at: count(v.at) } : null
}

function stats(v: unknown): ProfileStats | null {
  if (!isObj(v) || !count(v.plays)) return null
  return {
    plays: count(v.plays),
    totalMs: count(v.total_ms),
    tracks: count(v.tracks),
    artists: count(v.artists),
    streakDays: count(v.streak_days),
  }
}

function likes(v: unknown): PublicProfile['likes'] {
  if (!isObj(v) || !count(v.count)) return null
  return { count: count(v.count), tracks: compact(list(v.tracks).map(track)) }
}

function playlist(v: unknown): PublicPlaylist | null {
  if (!isObj(v) || !text(v.id)) return null
  return {
    id: text(v.id),
    name: text(v.name),
    trackCount: count(v.track_count),
    durationMs: count(v.duration_ms),
    covers: compact(list(v.covers).map(safeImage)),
  }
}

function showcaseItem(v: unknown): ShowcaseItem | null {
  if (!isObj(v) || !text(v.title)) return null
  return {
    kind: text(v.kind),
    ref: text(v.ref),
    title: text(v.title),
    subtitle: text(v.subtitle),
    coverUrl: safeImage(v.cover_url),
  }
}

const STATUS_MAX = 80
const BIO_MAX = 190
const LINKS_MAX = 5

const colorOf = (v: unknown): string | null => (typeof v === 'string' ? (PROFILE_COLORS[v] ?? null) : null)

function link(v: unknown): ProfileLink | null {
  if (!isObj(v)) return null
  const kind = LINK_KINDS.find((k) => k === v.kind)
  const url = text(v.url)
  // ссылка — только http(s) с доменом: `javascript:` и прочее в href не попадёт
  return kind && /^https?:\/\/[^\s"'<>/]+\.[^\s"'<>]+$/i.test(url) && url.length <= 300 ? { kind, url } : null
}

/** `look` сервера → вид шапки. Неизвестные значения — как будто их нет (как на ПК). */
export function readLook(v: unknown): ProfileLook | null {
  if (!isObj(v)) return null
  return {
    color: colorOf(v.color),
    color2: colorOf(v.nick_color2),
    effect: NICK_EFFECTS.find((e) => e === v.nick_effect) ?? 'none',
    status: text(v.status).slice(0, STATUS_MAX),
    bio: text(v.bio).slice(0, BIO_MAX),
    links: compact(list(v.links).map(link)).slice(0, LINKS_MAX),
    bannerUrl: safeImage(v.banner_url),
    backgroundUrl: safeImage(v.background_url),
  }
}

function topArtist(v: unknown): TopArtist | null {
  return isObj(v) && text(v.name)
    ? { name: text(v.name), plays: count(v.plays), coverUrl: safeImage(v.cover_url), ref: text(v.ref) || null }
    : null
}

const RHYTHM_DAYS = 30

function rhythm(v: unknown): readonly number[] | null {
  if (!Array.isArray(v) || v.length !== RHYTHM_DAYS) return null
  const days = v.map((m) => (typeof m === 'number' && Number.isFinite(m) && m > 0 ? Math.round(m) : 0))
  return days.some((m) => m > 0) ? days : null
}

function rankedTrack(v: unknown): RankedTrack | null {
  const t = track(v)
  return t && isObj(v) ? { ...t, plays: count(v.plays) } : null
}

/** Сводка ритма под полосой: сколько дней из 30 слушал и сколько в среднем в такой день. */
export function rhythmSummary(days: readonly number[]): { readonly active: number; readonly avgMin: number; readonly max: number } {
  const on = days.filter((m) => m > 0)
  return {
    active: on.length,
    avgMin: on.length ? Math.round(on.reduce((a, b) => a + b, 0) / on.length) : 0,
    max: Math.max(0, ...days),
  }
}

/** Доля каждого исполнителя от всех прослушиваний (`stats.plays`), в целых процентах; меньше процента — 0.
 *  Делить на сумму только показанного топа нельзя: два исполнителя из ста дали бы «75 %». Нет итога — null. */
export function artistShares(artists: readonly TopArtist[], totalPlays: number): number[] | null {
  if (totalPlays <= 0) return null
  return artists.map((a) => Math.min(100, Math.round((a.plays / totalPlays) * 100)))
}

/** Трек для 404 (`GET /public/charts/pick`): 200 с треком — он, иначе (204, ошибка, кривой ответ) — null. */
export function readPick(status: number, body: unknown): PublicTrack | null {
  if (status !== 200 || !isObj(body)) return null
  return track(body.track)
}

/** Ответ сервера → что показать. 404 — такого профиля нет; кривой ответ — ошибка, а не пустая страница. */
export function readProfile(status: number, body: unknown, username: string): ProfileResult {
  if (status === 404) return { kind: 'missing' }
  if (status !== 200 || !isObj(body)) return { kind: 'error' }
  const b = body
  const name = text(b.username) || username
  const playlists = Array.isArray(b.playlists) ? compact(b.playlists.map(playlist)) : null
  return {
    kind: 'found',
    profile: {
      username: name,
      displayName: text(b.display_name) || name,
      number: Number.isInteger(b.number) && (b.number as number) > 0 ? (b.number as number) : null,
      createdAt: count(b.created_at) || null,
      avatarUrl: safeImage(b.avatar_url),
      now: count(b.now),
      nowPlaying: liveTrack(b.now_playing),
      lastPlayed: lastPlayed(b.last_played),
      stats: stats(b.stats),
      topArtists: compact(list(b.top_artists).map(topArtist)),
      likes: likes(b.likes),
      playlists: playlists?.length ? playlists : null,
      playlistCount: Math.max(count(b.playlist_count), playlists?.length ?? 0),
      showcase: compact(list(b.showcase).map(showcaseItem)),
      friends: friendsBlock(b.friends),
      rhythm: rhythm(b.listening_rhythm),
      topTracks: compact(list(b.top_tracks).map(rankedTrack)).slice(0, 5),
      deep: b.deep === true,
      look: readLook(b.look),
      private: SECTIONS.filter((s) => list(b.private).includes(s)),
    },
  }
}

/** Есть ли что показать, кроме шапки. Нет — сайт рисует «пока тихо», а не ряд нулей. */
export function hasContent(p: PublicProfile): boolean {
  return !!(
    p.nowPlaying || p.lastPlayed || p.stats || p.topArtists.length || p.likes || p.playlists || p.showcase.length || p.friends ||
    p.topTracks.length
  )
}

/** Обложки, по которым профиль узнаётся: что играет, топ исполнителей, Любимые, витрина — без повторов. */
export function profileCovers(p: PublicProfile, max = 4): string[] {
  const all = [
    p.nowPlaying?.coverUrl,
    p.lastPlayed?.track.coverUrl,
    ...p.topTracks.map((t) => t.coverUrl),
    ...p.topArtists.map((a) => a.coverUrl),
    ...(p.likes?.tracks.map((t) => t.coverUrl) ?? []),
    ...p.showcase.map((s) => s.coverUrl),
  ]
  return [...new Set(all.filter((u): u is string => !!u))].slice(0, max)
}

/** Что играет (или играло последним) — по этому страница решает, перерисовываться ли после тихого обновления. */
export function liveKey(p: PublicProfile): string {
  return p.nowPlaying ? `now:${p.nowPlaying.ref}:${p.nowPlaying.title}` : p.lastPlayed ? `last:${p.lastPlayed.track.ref}` : ''
}

/** Где сейчас трек: позиция снимка + сколько прошло с него (по часам сервера) + сколько страница уже открыта. */
export function livePosition(t: LiveTrack, serverNow: number, openMs: number): number {
  const since = t.updatedAt && serverNow >= t.updatedAt ? serverNow - t.updatedAt : 0
  const pos = t.positionMs + since + Math.max(0, openMs)
  return t.durationMs ? Math.min(pos, t.durationMs) : pos
}

/** Давность для «Последнее · 2 часа назад»: число и единица для `Intl.RelativeTimeFormat`; меньше минуты — null. */
export function agoParts(ms: number): { readonly n: number; readonly unit: 'minute' | 'hour' | 'day' } | null {
  const min = Math.floor(ms / 60_000)
  if (min < 1) return null
  if (min < 60) return { n: min, unit: 'minute' }
  const hours = Math.floor(min / 60)
  return hours < 24 ? { n: hours, unit: 'hour' } : { n: Math.floor(hours / 24), unit: 'day' }
}

/** Ссылка на страницу трека (`page` — `/t/` нужного языка, дальше `#…` из `share-link.ts`) по ref вида `sc:123`;
 *  неизвестный сервис или id — null. */
export function trackHref(t: PublicTrack, page: string): string | null {
  const cut = t.ref.indexOf(':')
  const src = t.ref.slice(0, cut)
  const id = t.ref.slice(cut + 1)
  if (cut < 1 || !isShareService(src) || !validId(src, id)) return null
  const data: ShareData = { t: t.title, a: t.artist, src, ids: { [src]: id } }
  if (t.durationMs) data.d = Math.round(t.durationMs / 1000)
  if (validCover(t.coverUrl)) data.c = t.coverUrl
  try {
    return `${page}#${encodeShare(data)}`
  } catch {
    return null
  }
}

/** Куда ведёт клик: страница сайта (`external: false`) или сервис в новой вкладке. */
export interface Target {
  readonly url: string
  readonly external: boolean
}

// ref исполнителя и альбома → страница сервиса (те же префиксы, что в клиентах: `providers/links.rs`).
// У SoundCloud (`sca:`, `scalb:`) есть только числовой id, страницы по нему нет — для них остаётся поиск.
const SERVICE_PAGES: readonly (readonly [RegExp, string])[] = [
  [/^yma:(\d{1,12})$/, 'https://music.yandex.ru/artist/'],
  [/^ymalb:(\d{1,12})$/, 'https://music.yandex.ru/album/'],
  [/^spa:([A-Za-z0-9]{22})$/, 'https://open.spotify.com/artist/'],
  [/^spalb:([A-Za-z0-9]{22})$/, 'https://open.spotify.com/album/'],
  [/^yta:([\w-]{1,64})$/, 'https://music.youtube.com/channel/'],
  [/^ytalb:([\w-]{1,64})$/, 'https://music.youtube.com/browse/'],
]

export function servicePage(ref: string): string | null {
  for (const [re, base] of SERVICE_PAGES) {
    const m = re.exec(ref)
    if (m) return base + m[1]
  }
  return null
}

/** Поиск на SoundCloud: когда страницы по ref нет, лучше открыть поиск, чем оставить мёртвую плитку. */
export function searchPage(kind: 'artist' | 'album' | 'track', query: string): string | null {
  const q = query.replace(/\s+/g, ' ').trim().slice(0, 120)
  if (!q) return null
  const path = kind === 'artist' ? 'people' : kind === 'album' ? 'albums' : 'sounds'
  return `https://soundcloud.com/search/${path}?q=${encodeURIComponent(q)}`
}

/** Исполнитель из «Чаще всего слушает»: страница в сервисе по ref, без него — поиск по имени. */
export function artistTarget(a: Pick<TopArtist, 'name' | 'ref'>): Target | null {
  const url = (a.ref ? servicePage(a.ref) : null) ?? searchPage('artist', a.name)
  return url ? { url, external: true } : null
}

/** Элемент витрины: трек — страница трека на сайте, альбом и исполнитель — страница сервиса или поиск. Плейлист ссылки
 *  не имеет (его открывает сам профиль, `playlist_tracks`) — null. */
export function showcaseTarget(item: ShowcaseItem, trackPage: string): Target | null {
  if (item.kind === 'playlist') return null
  if (item.kind === 'track') {
    const page = trackHref({ ref: item.ref, title: item.title, artist: item.subtitle, coverUrl: item.coverUrl, durationMs: null }, trackPage)
    if (page) return { url: page, external: false }
  }
  const direct = item.ref ? servicePage(item.ref) : null
  if (direct) return { url: direct, external: true }
  const kind = item.kind === 'artist' ? 'artist' : item.kind === 'album' ? 'album' : 'track'
  const url = searchPage(kind, kind === 'artist' ? item.title : `${item.title} ${item.subtitle}`)
  return url ? { url, external: true } : null
}

/** Страница списка треков: `{tracks, next}` Любимых (`GET /public/users/{u}/likes`); `next` — следующий `after` или null. */
export function readLikesPage(status: number, body: unknown): { readonly tracks: PublicTrack[]; readonly next: number | null } | null {
  if (status !== 200 || !isObj(body)) return null
  const next = typeof body.next === 'number' && Number.isInteger(body.next) && body.next > 0 ? body.next : null
  return { tracks: compact(list(body.tracks).map(track)), next }
}

/** Открытый плейлист профиля с треками (`GET /public/users/{u}/playlists/{id}`); нет доступа или кривой ответ — null. */
export function readPlaylistTracks(
  status: number,
  body: unknown,
): { readonly name: string; readonly tracks: PublicTrack[]; readonly truncated: boolean } | null {
  if (status !== 200 || !isObj(body)) return null
  return { name: text(body.name), tracks: compact(list(body.tracks).map(track)), truncated: body.truncated === true }
}

/** Длина трека `3:07`, час и больше — `1:02:05`. */
export function formatDuration(ms: number): string {
  const s = Math.round(ms / 1000)
  const h = Math.floor(s / 3600)
  const m = Math.floor((s % 3600) / 60)
  const sec = String(s % 60).padStart(2, '0')
  return h ? `${h}:${String(m).padStart(2, '0')}:${sec}` : `${m}:${sec}`
}

/** Сколько всего слушал: целые часы, меньше часа — минуты (хотя бы одна). */
export function listenParts(ms: number): { readonly unit: 'h' | 'min'; readonly n: number } {
  const hours = Math.floor(ms / 3_600_000)
  return hours >= 1 ? { unit: 'h', n: hours } : { unit: 'min', n: Math.max(1, Math.round(ms / 60_000)) }
}
