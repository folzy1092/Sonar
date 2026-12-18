// «Поделиться» треком: ссылка на страницу сайта `try-sonar.ru/t/#…` (docs/SPACE_SHARE_PROMPT.md §3).
// Формат — `share-link.ts` (копия файла сайта, байт в байт); здесь — сборка данных из трека и двойников.
import { invoke } from '@tauri-apps/api/core'
import { isTauri } from './tauri'
import type { ShareTwins, Track } from './api'
import { isShareService, pickPlay, scPath, shareBody, shareUrl, shortUrl, validCover, validId, type ShareData, type ShareService } from './share-link'

const ref = (r: string) => {
  const i = r.indexOf(':')
  return i < 0 ? null : { service: r.slice(0, i), id: r.slice(i + 1) }
}

/** Трек + найденные двойники → данные ссылки. Локальный файл и чужие ref — null (делиться нечем). */
export function shareData(track: Track, twins?: ShareTwins | null): ShareData | null {
  const own = ref(track.ref)
  if (!own || !isShareService(own.service) || !validId(own.service, own.id)) return null
  const src: ShareService = own.service
  const ids: ShareData['ids'] = { [src]: own.id }
  for (const r of Object.values(twins?.refs ?? {})) {
    const p = ref(r)
    if (p && isShareService(p.service) && !ids[p.service] && validId(p.service, p.id)) ids[p.service] = p.id
  }
  const scUrl = src === 'sc' ? track.url : twins?.urls.sc
  const data: ShareData = {
    t: track.title,
    a: track.artist,
    src,
    ids,
    d: track.duration_ms > 0 ? Math.round(track.duration_ms / 1000) : undefined,
    c: validCover(track.cover_url) ? track.cover_url : undefined,
    sl: scPath(scUrl),
    play: pickPlay(ids, twins?.sc_full ?? false),
  }
  return data
}

export function shareLink(track: Track, twins: ShareTwins | null | undefined, lang: string): string | null {
  const data = shareData(track, twins)
  return data ? shareUrl(data, lang) : null
}

/** Сколько ждёт код короткой ссылки карточка строк (`shortLinkOnly`). */
export const SHORT_WAIT_MS = 4000

async function shortOf(
  data: ShareData,
  lang: string,
  getCode: ((body: Record<string, unknown>) => Promise<string>) | null,
  wait: number,
): Promise<string | null> {
  const code = await codeOf(data, getCode, wait)
  return code ? shortUrl(code, lang) : null
}

/** Сколько «Поделиться → Ссылкой» ждёт код до копирования: дальше — длинная ссылка с честным тостом. */
export const QUICK_WAIT_MS = 1500

type CodeGetter = (body: Record<string, unknown>) => Promise<string>

// `${userId}:${ref}` → код короткой ссылки; живёт до перезапуска или выхода из аккаунта (`clearShareCodes`).
// Код стабилен по src + id (сервер), но принадлежит аккаунту: у другого пользователя кэш не читаем и не пишем.
const codeCache = new Map<string, string>()
const cacheKey = (userId: string, ref: string) => `${userId}:${ref}`

/** Выход из аккаунта (отозванная сессия, бан): коды прежнего пользователя забываем. */
export const clearShareCodes = () => codeCache.clear()

/** Кто сейчас делится: `userId` — на момент нажатия (null — не вошёл, кэш не трогаем); `currentUserId` — кто в аккаунте
 *  сейчас: код, пришедший после выхода или смены аккаунта, в кэш не попадает. */
export interface ShareWho {
  userId: string | null
  currentUserId?: () => string | null
}

const storeCode = (who: ShareWho, ref: string, code: string) => {
  if (!who.userId || !shortUrl(code)) return
  if ((who.currentUserId ? who.currentUserId() : who.userId) !== who.userId) return
  codeCache.set(cacheKey(who.userId, ref), code)
}

/** Быстрая ссылка для буфера: код из кэша — сразу; иначе спрашиваем сервер по данным без двойников и параллельно
 *  ищем двойников (`getTwins`), всё в одном бюджете `wait`. Код не получили (не вошёл, офлайн, ошибка, таймаут) —
 *  длинная ссылка, `short: false`, с теми двойниками, что успели. */
export async function quickShareLink(
  track: Track,
  lang: string,
  getCode: CodeGetter | null,
  who: ShareWho,
  getTwins: ((track: Track) => Promise<ShareTwins | null>) | null = null,
  wait = QUICK_WAIT_MS,
): Promise<{ url: string; short: boolean } | null> {
  const data = shareData(track)
  if (!data) return null
  const cached = who.userId ? codeCache.get(cacheKey(who.userId, track.ref)) : undefined
  const cachedUrl = cached ? shortUrl(cached, lang) : null
  if (cachedUrl) return { url: cachedUrl, short: true }
  let timer: ReturnType<typeof setTimeout> | undefined
  let timedOut = false
  const deadline = new Promise<null>((ok) => {
    timer = setTimeout(() => { timedOut = true; ok(null) }, wait)
  })
  try {
    // код кладём в кэш и когда он пришёл после таймаута: повторное «Скопировать» отдаст короткую сразу
    const codeP = getCode
      ? getCode(shareBody(data)).then(
          (c) => (storeCode(who, track.ref, c), c),
          () => null,
        )
      : Promise.resolve(null)
    const twinsP = getTwins ? getTwins(track).catch(() => null) : Promise.resolve(null)
    const code = await Promise.race([codeP, deadline])
    const url = code ? shortUrl(code, lang) : null
    if (url) return { url, short: true }
    const reason = !who.userId ? 'signed-out' : !getCode ? 'offline-or-unavailable' : timedOut ? 'timeout' : 'error'
    if (isTauri) void invoke('log_frontend', { level: 'info', message: 'share: long link / ' + reason }).catch(() => {})
    const twins = await Promise.race([twinsP, deadline])
    return { url: shareUrl(shareData(track, twins) ?? data, lang), short: false }
  } finally {
    clearTimeout(timer)
  }
}

/** Фон после копирования: ищем двойников, и если появились новые сервисы — повторный запрос кода, чтобы страница
 *  ссылки получила их (сервер вернёт тот же код и обновит данные). Лучшее усилие: ошибки глушим. */
export async function enrichShare(
  track: Track,
  getTwins: (track: Track) => Promise<ShareTwins | null>,
  getCode: CodeGetter,
  who: ShareWho,
): Promise<void> {
  try {
    const base = shareData(track)
    if (!base) return
    const twins = await getTwins(track)
    const enriched = shareData(track, twins)
    if (!enriched || Object.keys(enriched.ids).length <= Object.keys(base.ids).length) return
    storeCode(who, track.ref, await getCode(shareBody(enriched)))
  } catch {
    // лучшее усилие: ссылка уже в буфере, страница просто останется без двойников
  }
}

/** Код короткой ссылки или null (нет getCode, ошибка, не уложились в `wait`). */
async function codeOf(data: ShareData, getCode: CodeGetter | null, wait: number): Promise<string | null> {
  if (!getCode) return null
  let timer: ReturnType<typeof setTimeout> | undefined
  const timeout = new Promise<null>((ok) => {
    timer = setTimeout(() => ok(null), wait)
  })
  try {
    return await Promise.race([getCode(shareBody(data)).catch(() => null), timeout])
  } finally {
    clearTimeout(timer)
  }
}

/** Только короткая ссылка (карточка строк, PACK_2 §5): сервер не ответил — null, длинную на картинку не пишем. */
export async function shortLinkOnly(
  track: Track,
  lang: string,
  getCode: ((body: Record<string, unknown>) => Promise<string>) | null,
  wait = SHORT_WAIT_MS,
): Promise<string | null> {
  const data = shareData(track)
  return data ? shortOf(data, lang, getCode, wait) : null
}

/** Можно ли делиться треком (кнопка в меню): локальным файлом — нет. */
export const canShare = (track: Track) => shareData(track) !== null
