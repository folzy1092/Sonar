// Страница трека `/t/#…`: куда ведут кнопки сервисов, что встраивать, текст (lrclib → сервер Sonar). Чистые функции —
// разметку и сеть делает `scripts/track.ts`.
import type { ShareData, ShareService } from './share-link'

export type LinkService = ShareService | 'am'
/** Порядок кнопок «Где послушать». */
export const LINK_ORDER: readonly LinkService[] = ['ym', 'sp', 'am', 'yt', 'sc']

export interface ServiceLink {
  readonly service: LinkService
  readonly href: string
  /** Прямая ссылка на трек (а не поиск в сервисе). */
  readonly direct: boolean
}

export const query = (d: Pick<ShareData, 't' | 'a'>) => [d.a, d.t].filter(Boolean).join(' ')

function direct(service: LinkService, d: ShareData): string | null {
  const id = service === 'am' ? undefined : d.ids[service]
  switch (service) {
    case 'ym':
      return id ? `https://music.yandex.ru/track/${id}` : null
    case 'sp':
      return id ? `https://open.spotify.com/track/${id}` : null
    case 'yt':
      return id ? `https://music.youtube.com/watch?v=${id}` : null
    case 'sc':
      return d.sl ? `https://soundcloud.com/${d.sl}` : null
    case 'am':
      return null
  }
}

function search(service: LinkService, q: string): string {
  const e = encodeURIComponent(q)
  switch (service) {
    case 'ym':
      return `https://music.yandex.ru/search?text=${e}`
    case 'sp':
      return `https://open.spotify.com/search/${e}`
    case 'am':
      return `https://music.apple.com/search?term=${e}`
    case 'yt':
      return `https://music.youtube.com/search?q=${e}`
    case 'sc':
      return `https://soundcloud.com/search/sounds?q=${e}`
  }
}

/** Кнопки: найденные — прямыми ссылками и первыми, остальные — поиском в сервисе. */
export function serviceLinks(d: ShareData): ServiceLink[] {
  const q = query(d)
  const all = LINK_ORDER.map((service) => {
    const href = direct(service, d)
    return href ? { service, href, direct: true } : { service, href: search(service, q), direct: false }
  })
  return [...all.filter((l) => l.direct), ...all.filter((l) => !l.direct)]
}

/** Встройка плеера. YouTube — без cookie до нажатия (`youtube-nocookie.com`), JS API — по postMessage. */
export function embedUrl(d: ShareData, origin: string): string | null {
  if (d.play === 'yt' && d.ids.yt) {
    const p = new URLSearchParams({ enablejsapi: '1', origin, playsinline: '1', rel: '0', autoplay: '1' })
    return `https://www.youtube-nocookie.com/embed/${d.ids.yt}?${p}`
  }
  if (d.play === 'sc' && d.ids.sc) {
    const p = new URLSearchParams({
      url: `https://api.soundcloud.com/tracks/${d.ids.sc}`,
      auto_play: 'true',
      visual: 'false',
      show_comments: 'false',
      show_user: 'false',
      show_reposts: 'false',
      show_teaser: 'false',
      hide_related: 'true',
      buying: 'false',
      sharing: 'false',
      download: 'false',
    })
    return `https://w.soundcloud.com/player/?${p}`
  }
  return null
}

/** Обложка: из ссылки, иначе превью YouTube (оно есть у любого ролика), иначе нет. */
export function coverUrl(d: ShareData): string | null {
  if (d.c) return d.c
  if (d.ids.yt) return `https://i.ytimg.com/vi/${d.ids.yt}/hqdefault.jpg`
  return null
}

/** `sonar://track/<ref>` — открыть в приложении. Ref — того сервиса, откуда делились. */
export function appLink(d: ShareData): string | null {
  const id = d.ids[d.src]
  return id ? `sonar://track/${d.src}:${id}` : null
}

// ——— текст ———

export interface LrcLine {
  /** Начало строки, с. */
  readonly at: number
  readonly text: string
}

const LRC_TIME = /\[(\d{1,3}):(\d{1,2}(?:[.:]\d{1,3})?)\]/g

/** LRC → строки по времени. Несколько меток у строки — строка повторяется. Пустые строки — паузы. */
export function parseLrc(lrc: string): LrcLine[] {
  const out: LrcLine[] = []
  for (const raw of lrc.split(/\r?\n/)) {
    const stamps = [...raw.matchAll(LRC_TIME)]
    if (!stamps.length) continue
    const text = raw.replace(LRC_TIME, '').trim()
    for (const m of stamps) out.push({ at: Number(m[1]) * 60 + Number(m[2].replace(':', '.')), text })
  }
  return out.sort((a, b) => a.at - b.at)
}

/** Номер текущей строки (−1 — до первой). Двоичный поиск: вызывается на каждом кадре. */
export function lineAt(lines: readonly LrcLine[], t: number): number {
  let lo = 0
  let hi = lines.length - 1
  let ans = -1
  while (lo <= hi) {
    const mid = (lo + hi) >> 1
    if (lines[mid].at <= t + 0.15) {
      ans = mid
      lo = mid + 1
    } else hi = mid - 1
  }
  return ans
}

const DASH_SPLIT = /\s+[-‐-―−]\s+/
/** Хвосты названия, которые мешают lrclib: «(slowed)», «[Official Video]», «prod. …», «feat. …». */
const TITLE_TAILS = [
  /\s*[([][^()[\]]*(?:slowed|sped|speed|reverb|nightcore|official|video|audio|lyrics?|visualizer|prod|remaster)[^()[\]]*[)\]]\s*$/i,
  /\s+(?:prod(?:uced)?\.?|feat\.?|ft\.?)\s.*$/i,
  /\.(?:mp3|wav|flac|m4a)\s*$/i,
]

export function cleanTitle(title: string): string {
  let t = title.trim()
  for (let i = 0; i < 4; i++) {
    const before = t
    for (const re of TITLE_TAILS) t = t.replace(re, '').trim()
    if (t === before) break
  }
  return t || title.trim()
}

const norm = (s: string) => s.toLowerCase().replace(/[\s_-]+/g, ' ').trim()

/** Кто залил на SoundCloud — первая часть пути `sl` (`blissful-overdose/anniversary` → «blissful overdose»). */
export function uploaderOf(sl: string | undefined): string {
  const slug = sl ? sl.split('/')[0] : ''
  // «user-123456» — безымянный путь SoundCloud, не исполнитель
  return slug && !/^user-\d+$/.test(slug) ? slug.replace(/[_-]+/g, ' ').trim() : ''
}

/** Разбор «АРТИСТ - ТРЕК» (облегчённый `title_split` приложений): слева заливший — артист трека, иначе левая часть. */
function dashPair(d: Pick<ShareData, 't' | 'a' | 'sl'>): [string, string] | null {
  const parts = d.t.split(DASH_SPLIT)
  if (parts.length !== 2) return null
  const left = parts[0].trim()
  const isUploader = norm(left) === norm(d.a) || norm(left) === norm(uploaderOf(d.sl))
  return [isUploader ? d.a : left, parts[1]]
}

/**
 * Пары (артист, название) для lrclib по очереди (как `title_split` приложений, `docs/TITLE_SPLIT.md`): как есть →
 * разбор «АРТИСТ - ТРЕК» в названии → «залил → полное название» (исполнитель — первая часть пути SoundCloud, название
 * — «артист - трек»: так перезалив лежит в lrclib, когда приложение показало настоящего артиста).
 */
export function lyricsPairs(d: Pick<ShareData, 't' | 'a' | 'sl'>): Array<[string, string]> {
  const out: Array<[string, string]> = []
  const add = (a: string, t: string) => {
    const pair: [string, string] = [a.trim(), cleanTitle(t)]
    if (pair[0] && pair[1] && !out.some((p) => norm(p[0]) === norm(pair[0]) && norm(p[1]) === norm(pair[1]))) out.push(pair)
  }
  add(d.a, d.t)
  const split = dashPair(d)
  if (split) add(...split)
  const uploader = uploaderOf(d.sl)
  if (uploader && norm(uploader) !== norm(d.a) && !split) add(uploader, `${d.a} - ${d.t}`)
  return out
}

/** Одна пара для сервера (Genius ищет по настоящему артисту и чистому названию, как `search_pair`). */
export function serverPair(d: Pick<ShareData, 't' | 'a' | 'sl'>): [string, string] {
  const split = dashPair(d)
  return split ? [split[0].trim(), cleanTitle(split[1])] : [d.a.trim(), cleanTitle(d.t)]
}

// ——— откуда текст ———

export type LyricsSource = 'lrclib' | 'genius' | 'sonar'

export type Lyrics =
  | { kind: 'synced'; lines: LrcLine[]; source: LyricsSource }
  | { kind: 'plain'; text: string; source: LyricsSource }
  | { kind: 'none' }

/** Ответ `GET /api/public/lyrics` → обычный текст; чужая форма — как «нет текста». */
export function fromServer(json: unknown): Lyrics | null {
  if (!json || typeof json !== 'object') return null
  const { source, plain } = json as { source?: unknown; plain?: unknown }
  if ((source !== 'genius' && source !== 'sonar') || typeof plain !== 'string' || !plain.trim()) return null
  return { kind: 'plain', text: plain.trim(), source }
}

/**
 * Порядок источников (PACK_3 §4): сначала lrclib (синхронный — караоке), не нашлось — сервер Sonar (свой текст
 * «для всех» → Genius). Сбой одного не мешает другому; ошибка — только если не ответил ни один и текста нет.
 */
export async function lyricsInOrder(lrclib: () => Promise<Lyrics | null>, server: () => Promise<Lyrics | null>): Promise<Lyrics> {
  let failed: unknown = null
  for (const step of [lrclib, server]) {
    try {
      const got = await step()
      if (got && got.kind !== 'none') return got
    } catch (e) {
      failed ??= e
    }
  }
  if (failed) throw failed
  return { kind: 'none' }
}

export interface LrclibHit {
  readonly duration?: number
  readonly syncedLyrics?: string | null
  readonly plainLyrics?: string | null
  readonly instrumental?: boolean
}

/** Из выдачи `/api/search` — лучшая: длительность ±3 с (если знаем), синхронный текст — выше. */
export function bestHit<T extends LrclibHit>(hits: readonly T[], duration?: number): T | null {
  const ok = hits.filter((h) => (h.syncedLyrics || h.plainLyrics) && (!duration || !h.duration || Math.abs(h.duration - duration) <= 3))
  return ok.find((h) => h.syncedLyrics) ?? ok[0] ?? null
}

export function formatTime(sec: number): string {
  const s = Math.max(0, Math.floor(sec))
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`
}
