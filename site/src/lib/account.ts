// Кабинет `/account` (docs/WEB_ACCOUNT.md Э2): чистая логика без DOM и сети — вкладки и их хэш, разбор ответов
// `/api/web/*` (docs/API.md §1а), даты и ссылки. Живая часть — scripts/account.ts. Ответам сервера не доверяем:
// кривое поле — пустое значение, страница не падает.
import { href, type Lang } from '../i18n'
import { normalizeUsername } from './plans'

// ---- вкладки ----

/** Порядок — порядок в ряду. Новая вкладка: id сюда, компонент в `components/account/` и в `AccountApp.astro`. */
export const TAB_IDS = ['profile', 'subscription', 'security', 'purchases', 'support', 'download'] as const
export type TabId = (typeof TAB_IDS)[number]
export const DEFAULT_TAB: TabId = 'profile'

export function isTabId(v: string): v is TabId {
  return (TAB_IDS as readonly string[]).includes(v)
}

/** `#security` → `security`; пусто, чужое или битый адрес — «Профиль». Хвост после `/` (`#support/12` — открытое
 *  обращение) вкладку не меняет: разбирает его сама вкладка. */
export function parseTabHash(hash: string): TabId {
  let id = hash.replace(/^#/, '')
  try {
    id = decodeURIComponent(id)
  } catch {
    return DEFAULT_TAB
  }
  id = id.split('/')[0].toLowerCase()
  return isTabId(id) ? id : DEFAULT_TAB
}

export const tabHash = (id: TabId): string => `#${id}`

/** Стрелки, Home и End по ряду вкладок (с переходом по кругу); другая клавиша — `null`. */
export function moveTab(current: TabId, key: string): TabId | null {
  const i = TAB_IDS.indexOf(current)
  if (key === 'Home') return TAB_IDS[0]
  if (key === 'End') return TAB_IDS[TAB_IDS.length - 1]
  if (key === 'ArrowRight') return TAB_IDS[(i + 1) % TAB_IDS.length]
  if (key === 'ArrowLeft') return TAB_IDS[(i - 1 + TAB_IDS.length) % TAB_IDS.length]
  return null
}

// ---- ответы сервера ----

const isObj = (v: unknown): v is Record<string, unknown> => typeof v === 'object' && v !== null && !Array.isArray(v)
const text = (v: unknown): string => (typeof v === 'string' ? v.trim() : '')
/** Предел даты в JS (±8,64·10¹⁵ мс): дальше `Intl` бросает `RangeError`. */
const MAX_TIME = 8.64e15
const timestamp = (v: unknown): number | null =>
  typeof v === 'number' && Number.isFinite(v) && v > 0 && v < MAX_TIME ? v : null

/** Адреса картинок профиля: сервер отдаёт `https://try-sonar.ru/api/…` или путь. CSP пускает только свой адрес,
 *  поэтому оставляем путь (`/api/…`), а чужой хост отбрасываем. */
export function localImage(v: unknown): string | null {
  const raw = text(v)
  if (!raw) return null
  if (raw.startsWith('/api/')) return raw
  try {
    const url = new URL(raw)
    const ours = url.protocol === 'https:' && /^(www\.)?try-sonar\.ru$/.test(url.hostname)
    return ours && url.pathname.startsWith('/api/') ? `${url.pathname}${url.search}` : null
  } catch {
    return null
  }
}

export interface AccountUser {
  readonly username: string
  readonly login: string
  readonly displayName: string
  readonly avatarUrl: string | null
  /** Когда создан аккаунт, мс. */
  readonly createdAt: number | null
}

export interface ApiKey {
  readonly key: string
  readonly createdAt: number | null
}

export interface AccountProfile {
  readonly user: AccountUser
  readonly bannerUrl: string | null
  readonly apiKey: ApiKey | null
}

export function readUser(raw: unknown): AccountUser | null {
  if (!isObj(raw)) return null
  const username = text(raw.username)
  if (!username) return null
  return {
    username,
    login: text(raw.login),
    displayName: text(raw.display_name) || username,
    avatarUrl: localImage(raw.avatar_url),
    createdAt: timestamp(raw.created_at),
  }
}

/** `{key, created_at}` из `POST /api/web/api-key` и поля `api_key` профиля. */
export function readApiKey(raw: unknown): ApiKey | null {
  if (!isObj(raw)) return null
  const key = text(raw.key)
  if (!key) return null
  return { key, createdAt: timestamp(raw.created_at) }
}

/** `GET /api/web/profile`: без пользователя профиля нет. */
export function readProfile(raw: unknown): AccountProfile | null {
  if (!isObj(raw)) return null
  const user = readUser(raw.user)
  if (!user) return null
  return { user, bannerUrl: localImage(raw.banner_url), apiKey: readApiKey(raw.api_key) }
}

/** Первая буква имени (или ника) — вместо аватара. */
export function avatarLetter(user: Pick<AccountUser, 'displayName' | 'username'>): string {
  const first = [...(user.displayName || user.username)][0] ?? ''
  return first.toUpperCase()
}

const KEY_MASK = '•'.repeat(24)

/** Ключ скрыт: от него остаётся только префикс до первого «_», длина не выдаётся. */
export function maskKey(key: string): string {
  const prefix = key.match(/^[a-z]{2,6}_/i)?.[0] ?? ''
  return `${prefix}${KEY_MASK}`
}

// ---- ошибки ----

export type ApiErrorKind = 'bad_credentials' | 'too_many' | 'banned' | 'unauthorized' | 'generic'

/** Код из `{error: {code, message}}` (docs/API.md, общий формат ошибок); нет — пусто. */
export function errorCode(data: unknown): string {
  if (!isObj(data) || !isObj(data.error)) return ''
  return text(data.error.code)
}

/** Какая это ошибка для человека. Сначала код, потом статус: `403 bad_origin` — не бан, а поломка запроса. */
export function apiErrorKind(status: number, data: unknown): ApiErrorKind {
  const code = errorCode(data)
  if (code === 'account_banned' || code === 'banned') return 'banned'
  if (code === 'bad_credentials') return 'bad_credentials'
  if (code === 'too_many' || status === 429) return 'too_many'
  if (code === 'unauthorized' || status === 401) return 'unauthorized'
  if (status === 403 && code !== 'bad_origin') return 'banned'
  return 'generic'
}

// ---- вход через Telegram ----

/** Как часто спрашивать, нажал ли человек «Разрешить» в боте. */
export const TELEGRAM_POLL_MS = 2000
/** Запас, если сервер не прислал срок: ссылка из бота живёт 5 минут. */
export const TELEGRAM_TTL_MS = 5 * 60 * 1000
/** Сколько ошибок сети подряд терпим, прежде чем бросить опрос. */
export const TELEGRAM_MAX_FAILS = 5

export interface TelegramStart {
  readonly requestId: string
  readonly link: string
  /** Когда ссылка перестанет работать, мс. */
  readonly expiresAt: number
}

const REQUEST_ID_RE = /^[A-Za-z0-9_-]{1,80}$/

/** `POST /api/web/telegram/start`. Ссылка — только на бота (`https://t.me/…`); срок в секундах приводим к мс. */
export function readTelegramStart(raw: unknown, now: number): TelegramStart | null {
  if (!isObj(raw)) return null
  const requestId = text(raw.request_id)
  const link = text(raw.link)
  if (!REQUEST_ID_RE.test(requestId) || !/^https:\/\/(t|telegram)\.me\/[^\s"'<>]+$/i.test(link)) return null
  const exp = raw.expires_at
  const expiresAt =
    typeof exp === 'number' && Number.isFinite(exp) && exp > 0 ? (exp < 1e11 ? exp * 1000 : exp) : now + TELEGRAM_TTL_MS
  return { requestId, link, expiresAt }
}

export type TelegramPoll = 'pending' | 'approved' | 'denied' | 'expired'

/** `POST /api/web/telegram/poll/{id}`: `rejected` (сервер) и `denied` — отказ; незнакомое — ждём дальше. */
export function readTelegramPoll(raw: unknown): TelegramPoll {
  const status = isObj(raw) ? text(raw.status) : ''
  if (status === 'approved') return 'approved'
  if (status === 'rejected' || status === 'denied') return 'denied'
  if (status === 'expired') return 'expired'
  return 'pending'
}

// ---- даты и ссылки ----

/** «декабря 2026» для «В Sonar с …»: месяц берём из полной даты, чтобы в русском, украинском и польском он стоял
 *  в родительном падеже («с декабря»), а не в именительном. */
export function sinceLabel(ms: number, lang: Lang, timeZone?: string): string {
  const parts = new Intl.DateTimeFormat(lang, { day: 'numeric', month: 'long', year: 'numeric', timeZone }).formatToParts(
    new Date(ms),
  )
  const pick = (type: string) => parts.find((p) => p.type === type)?.value ?? ''
  // по-испански «desde diciembre de 2026»
  const glue = lang === 'es' ? ' de ' : ' '
  return `${pick('month')}${glue}${pick('year')}`.trim()
}

/** «7 декабря 2026» — дата создания ключа. */
export function dayLabel(ms: number, lang: Lang, timeZone?: string): string {
  return new Intl.DateTimeFormat(lang, { day: 'numeric', month: 'long', year: 'numeric', timeZone }).format(new Date(ms))
}

/** Подставить дату в шаблон: если дата кончается точкой («17 марта 2027 г.»), а в шаблоне после `{date}` своя
 *  точка, вторую не ставим — без «г..». */
export function fillDate(template: string, date: string): string {
  return template.replace('{date}.', date.endsWith('.') ? date : `${date}.`).replace('{date}', date)
}

/** Публичный профиль: `/@ник` для русского, `/<язык>/@ник` для остальных; ника нет — `null`. */
export function profilePath(lang: Lang, username: string): string | null {
  const name = normalizeUsername(username)
  return name ? href(lang, `/@${name}`) : null
}
