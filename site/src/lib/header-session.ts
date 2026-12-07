// Шапка сайта (docs/WEB_ACCOUNT.md Э12): вошёл ли человек (cookie `sonar_who`) и запоминание реферального кода из
// `?ref=`. Чистая логика без DOM — живая часть в components/Header.astro. Намеренно не импортирует ничего тяжёлого:
// шапка есть на каждой странице.

/** Ник в cookie `sonar_who`: как `USERNAME_RE` в `plans.ts` (тест сверяет), но без его тяжёлых импортов. */
const NICK_RE = /^[a-z0-9_.]{3,32}$/

/** Алфавит кода — `REF_ALPHABET` в `server/sonar/accounts.py` (без 0, 1, I, O); менять в обоих местах. */
export const REF_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789'
export const REF_CODE_LENGTH = 6
const REF_CODE_RE = new RegExp(`^[${REF_ALPHABET}]{${REF_CODE_LENGTH}}$`)

export const REF_STORAGE_KEY = 'sonar.ref'
export const REF_TTL_MS = 30 * 24 * 60 * 60 * 1000

/** Ссылки на бота, которым дописываем код приглашения. Граница — конец строки, `/`, `?` или `#`: чужого бота
 *  `SonarMusicApp2` не трогаем. */
const BOT_LINK_RE = /^https:\/\/t\.me\/SonarMusicApp(?=$|[/?#])/

// ---- cookie `sonar_who` ----

/** Ник из строки `document.cookie`. Нет cookie, битое кодирование или не ник — `null` (значению не доверяем:
 *  оно идёт в адрес картинки и в подпись). */
export function readWho(cookieHeader: string): string | null {
  for (const part of cookieHeader.split(';')) {
    const eq = part.indexOf('=')
    if (eq < 0 || part.slice(0, eq).trim() !== 'sonar_who') continue
    let nick: string
    try {
      nick = decodeURIComponent(part.slice(eq + 1).trim())
    } catch {
      return null
    }
    return NICK_RE.test(nick) ? nick : null
  }
  return null
}

/** Адрес аватара — свой `/api`, CSP пускает его как `'self'`. */
export function avatarSrc(nick: string): string {
  return `/api/public/users/${encodeURIComponent(nick)}/avatar`
}

/** Буква в кружке, когда картинки нет: первая буква ника. */
export function nickLetter(nick: string): string {
  return ([...nick][0] ?? '').toUpperCase()
}

/** «Кабинет · @ник». `template` — переведённое «Кабинет · @{nick}». */
export function accountLabel(nick: string, template: string): string {
  return template.replace('{nick}', nick)
}

// ---- реферальный код ----

export const isRefCode = (v: unknown): v is string => typeof v === 'string' && REF_CODE_RE.test(v)

/** Код из `?ref=` (строка запроса адреса). Нет, не тот алфавит или длина — `null`. */
export function refFromSearch(search: string): string | null {
  const code = new URLSearchParams(search).get('ref')
  return isRefCode(code) ? code : null
}

/** Запись для `localStorage`. */
export function packRef(code: string, now: number): string {
  return JSON.stringify({ code, until: now + REF_TTL_MS })
}

/** Живой код из `localStorage`; нет, битая запись или срок вышел — `null`. */
export function readRef(raw: string | null, now: number): string | null {
  if (!raw) return null
  let data: unknown
  try {
    data = JSON.parse(raw)
  } catch {
    return null
  }
  if (typeof data !== 'object' || data === null) return null
  const { code, until } = data as { code?: unknown; until?: unknown }
  if (!isRefCode(code) || typeof until !== 'number' || !Number.isFinite(until) || until <= now) return null
  return code
}

/** Что записать в `localStorage` с этой страницы: вошедшему код не пишем (он уже внутри), без верного `?ref=` —
 *  тоже. Новый код заменяет прежний. `null` — ничего не писать. */
export function refToStore(who: string | null, search: string, now: number): string | null {
  if (who) return null
  const code = refFromSearch(search)
  return code ? packRef(code, now) : null
}

/** Ссылка на бота с `start=ref_<код>`. Чужую ссылку и ту, где `start` уже есть (`?start=report`), не меняем. */
export function withRefStart(link: string, code: string): string {
  if (!BOT_LINK_RE.test(link) || !isRefCode(code)) return link
  let url: URL
  try {
    url = new URL(link)
  } catch {
    return link
  }
  if (url.searchParams.has('start')) return link
  url.searchParams.set('start', `ref_${code}`)
  return url.href
}
