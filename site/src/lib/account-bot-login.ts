// Вход в кабинет по одноразовой ссылке из бота: `/account?t=<код>` (docs/WEB_ACCOUNT.md Э8). Здесь — чистая логика:
// достать код из адреса, убрать его из адреса и разобрать ответ `POST /api/web/bot-login`. Запросы — в `scripts/account.ts`.
import { apiErrorKind, errorCode, readUser } from './account'

/** Код из бота: буквы, цифры, «-» и «_», 20–64 знака. Всё остальное — не наш код, на сервер не шлём. */
const TOKEN_RE = /^[A-Za-z0-9_-]{20,64}$/
const TOKEN_PARAM = 't'

export interface LoginLink {
  /** Код для `POST /api/web/bot-login`; нет параметра или формат кривой — `null`. */
  readonly token: string | null
  /** Тот же адрес без параметра `t` (остальные параметры и `#хэш` на месте). Параметра не было — адрес как пришёл. */
  readonly cleanUrl: string
}

/** Достаёт код из адреса страницы. Параметр `t` убирается из `cleanUrl` в любом случае, даже если формат неверный. */
export function readLoginToken(href: string): LoginLink {
  let url: URL
  try {
    url = new URL(href)
  } catch {
    return { token: null, cleanUrl: href }
  }
  if (!url.searchParams.has(TOKEN_PARAM)) return { token: null, cleanUrl: href }
  const value = url.searchParams.get(TOKEN_PARAM) ?? ''
  url.searchParams.delete(TOKEN_PARAM)
  return { token: TOKEN_RE.test(value) ? value : null, cleanUrl: url.href }
}

export type BotLoginResult =
  | { readonly kind: 'ok'; readonly username: string }
  | { readonly kind: 'expired' }
  | { readonly kind: 'banned' }
  /** Сеть, 5xx, чужой Origin и прочее: код тут ни при чём — пробуем обычный путь через `GET /me`. */
  | { readonly kind: 'fallback' }

/** Что делать с ответом `POST /api/web/bot-login`: 200 → вошли, 400 `code_invalid` → ссылка устарела, бан → бан. */
export function readBotLogin(status: number, data: unknown): BotLoginResult {
  if (status >= 200 && status < 300) {
    const username = typeof data === 'object' && data !== null ? (data as { username?: unknown }).username : ''
    return { kind: 'ok', username: typeof username === 'string' ? username : '' }
  }
  if (status === 400 && errorCode(data) === 'code_invalid') return { kind: 'expired' }
  if (apiErrorKind(status, data) === 'banned') return { kind: 'banned' }
  return { kind: 'fallback' }
}

/** Ответ `GET /me` в том виде, который нужен для решения: живая сессия, нет сессии, бан. Остальное — ошибка сервера, до сюда не доходит. */
export type MeKind = 'ok' | 'unauthorized' | 'banned'

/** Что показать после `/me`. `codeExpired` — в адресе был код из бота, но сервер его не принял (старая ссылка). */
export type AfterMe = 'app' | 'login' | 'login-expired' | 'banned'

/** Устаревшая ссылка из бота не должна выкидывать на вход, если cookie ещё живая: сначала смотрим `/me`, и только без сессии говорим «ссылка устарела». */
export function afterMe(codeExpired: boolean, meKind: MeKind): AfterMe {
  if (meKind === 'ok') return 'app'
  if (meKind === 'banned') return 'banned'
  return codeExpired ? 'login-expired' : 'login'
}

/** Ник из ответа `GET /api/web/me` (`{user: {username}}`); нет или формат кривой — `null`. */
export function readMeUsername(data: unknown): string | null {
  const user = typeof data === 'object' && data !== null ? readUser((data as { user?: unknown }).user) : null
  return user?.username ?? null
}

/**
 * Что делать со ссылкой из бота. Сервер при входе по коду гасит прежнюю сессию браузера, поэтому, если человек уже вошёл
 * (`currentUsername` — ник из `/me`), молча входить нельзя: сначала спрашиваем. Нет кода — обычный старт; нет живой
 * сессии — входим по коду сразу.
 */
export type LinkEntry =
  | { readonly kind: 'normal' }
  | { readonly kind: 'login'; readonly token: string }
  | { readonly kind: 'confirm'; readonly token: string; readonly username: string }

export function decideLinkEntry(token: string | null, currentUsername: string | null): LinkEntry {
  if (!token) return { kind: 'normal' }
  if (currentUsername === null) return { kind: 'login', token }
  return { kind: 'confirm', token, username: currentUsername }
}
