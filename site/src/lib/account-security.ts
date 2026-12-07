// Вкладка «Безопасность» кабинета (docs/WEB_ACCOUNT.md Э4): чистая логика без DOM и сети — разбор ответов
// `/api/web/*` (docs/API.md «Вкладка «Безопасность»»), тексты ошибок по коду, «был в сети», порядок устройств,
// проверка ника при удалении. Живая часть — scripts/account-security.ts. Ответам сервера не доверяем: кривое поле —
// пустое значение, страница не падает.
import type { Lang } from '../i18n'
import { dayLabel, errorCode, readTelegramStart, type TelegramStart } from './account'
import { readDeepStatus, type DeepStatus } from './account-subscription'

const isObj = (v: unknown): v is Record<string, unknown> => typeof v === 'object' && v !== null && !Array.isArray(v)
const text = (v: unknown): string => (typeof v === 'string' ? v.trim() : '')
const MAX_TIME = 8.64e15
const timestamp = (v: unknown): number | null =>
  typeof v === 'number' && Number.isFinite(v) && v > 0 && v < MAX_TIME ? v : null

// ---- аккаунт: пароль и Telegram ----

export interface SecurityAccount {
  readonly username: string
  readonly hasPassword: boolean
  /** Привязан ли Telegram. */
  readonly telegramLinked: boolean
  /** Ник в Telegram; у привязанного может быть пустым. */
  readonly telegramName: string
  /** Sonar Deep из `user.subscription`; нет или кривой — `NO_DEEP`. */
  readonly deep: DeepStatus
}

/** `user` из `GET /api/web/me` и из `approved` опроса привязки. Нет ника — нет и аккаунта. */
export function readSecurityAccount(raw: unknown): SecurityAccount | null {
  if (!isObj(raw)) return null
  const username = text(raw.username)
  if (!username) return null
  const tg = isObj(raw.telegram) ? raw.telegram : null
  return {
    username,
    hasPassword: raw.has_password === true,
    telegramLinked: tg !== null,
    telegramName: tg ? text(tg.username).replace(/^@/, '') : '',
    deep: readDeepStatus(raw.subscription),
  }
}

/** Тело `GET /api/web/me`: `{user, device_id}`. */
export function readMeAccount(raw: unknown): SecurityAccount | null {
  return isObj(raw) ? readSecurityAccount(raw.user) : null
}

/** Ответ `approved` опроса привязки: `{status, user}`. */
export const readLinkedAccount = readMeAccount

/** `POST /api/web/telegram/link/start` — тот же вид, что у входа через Telegram. */
export const readLinkStart: (raw: unknown, now: number) => TelegramStart | null = readTelegramStart

export const PASSWORD_MIN = 8

export type PasswordProblem = 'short' | 'mismatch'

/** Новый пароль: не короче 8 символов и повтор совпадает. Всё хорошо — `null`. */
export function passwordProblem(next: string, repeat: string): PasswordProblem | null {
  if ([...next].length < PASSWORD_MIN) return 'short'
  if (next !== repeat) return 'mismatch'
  return null
}

// ---- ошибки ----

export type SecurityContext = 'password' | 'unlink' | 'delete' | 'other'

export type SecurityErrorKey =
  | 'bad_old_password'
  | 'bad_password'
  | 'password_short'
  | 'no_password'
  | 'session_too_new'
  | 'confirm_mismatch'
  | 'too_many'
  | 'unauthorized'
  | 'generic'

/** Какой текст показать человеку. Код сервера важнее статуса; `bad_password` в форме пароля — про старый пароль. */
export function securityErrorKey(status: number, data: unknown, context: SecurityContext = 'other'): SecurityErrorKey {
  const code = errorCode(data)
  if (code === 'bad_password') return context === 'password' ? 'bad_old_password' : 'bad_password'
  if (code === 'password_short') return 'password_short'
  if (code === 'no_password') return 'no_password'
  if (code === 'session_too_new') return 'session_too_new'
  if (code === 'confirm_mismatch') return 'confirm_mismatch'
  if (code === 'too_many' || status === 429) return 'too_many'
  if (code === 'unauthorized' || code === 'account_banned' || code === 'banned' || status === 401) return 'unauthorized'
  return 'generic'
}

// ---- приватность ----

export type Audience = 'everyone' | 'friends' | 'fof' | 'nobody'

export interface PrivacyField {
  /** Ключ настройки целиком, как в `/web/privacy` и в синке. */
  readonly key: string
  /** Допустимые значения в порядке показа; первое из списка — не обязательно умолчание. */
  readonly allowed: readonly Audience[]
  readonly default: Audience
}

const AUDIENCE: readonly Audience[] = ['everyone', 'friends', 'nobody']
const FRIENDS_ONLY: readonly Audience[] = ['friends', 'nobody']

/** 12 ключей `privacy.*` — те же значения, что у сервера (`web_security.PRIVACY`) и приложений (docs/SETTINGS.md
 *  «Приватность»; **менять в обоих местах**). Порядок — порядок строк на странице. */
export const PRIVACY_FIELDS: readonly PrivacyField[] = [
  { key: 'privacy.friend_requests', allowed: ['everyone', 'fof', 'nobody'], default: 'everyone' },
  { key: 'privacy.messages', allowed: FRIENDS_ONLY, default: 'friends' },
  { key: 'privacy.queue_add', allowed: FRIENDS_ONLY, default: 'friends' },
  { key: 'privacy.room_invites', allowed: AUDIENCE, default: 'friends' },
  { key: 'privacy.room_visible', allowed: AUDIENCE, default: 'friends' },
  { key: 'privacy.online', allowed: AUDIENCE, default: 'friends' },
  { key: 'privacy.device', allowed: AUDIENCE, default: 'friends' },
  { key: 'privacy.now_playing', allowed: AUDIENCE, default: 'everyone' },
  { key: 'privacy.stats', allowed: AUDIENCE, default: 'everyone' },
  { key: 'privacy.likes', allowed: AUDIENCE, default: 'everyone' },
  { key: 'privacy.playlists', allowed: AUDIENCE, default: 'everyone' },
  { key: 'privacy.friends', allowed: AUDIENCE, default: 'everyone' },
]

export type PrivacyValues = Readonly<Record<string, Audience>>

/** `GET` / `PUT /api/web/privacy`: объект `{ключ: значение}`. Чужое или недопустимое значение — умолчание ключа.
 *  Не объект — `null` (страница покажет «не загрузилось»). */
export function readPrivacy(raw: unknown): PrivacyValues | null {
  if (!isObj(raw)) return null
  const out: Record<string, Audience> = {}
  for (const field of PRIVACY_FIELDS) {
    const v = raw[field.key]
    out[field.key] = field.allowed.find((a) => a === v) ?? field.default
  }
  return out
}

/** Значение из `<select>` — допустимое для ключа или `null`. */
export function privacyChoice(key: string, value: string): Audience | null {
  return PRIVACY_FIELDS.find((f) => f.key === key)?.allowed.find((a) => a === value) ?? null
}

// ---- устройства ----

export type DevicePlatform = 'windows' | 'ios' | 'android' | 'browser' | 'other'

export interface SecurityDevice {
  readonly id: string
  readonly name: string
  readonly platform: DevicePlatform
  /** Версия системы («Windows 11», «iOS 18.1») или пусто. */
  readonly os: string
  readonly current: boolean
  readonly lastSeenAt: number | null
}

const PLATFORMS: readonly DevicePlatform[] = ['windows', 'ios', 'android', 'browser']

function readDevice(raw: unknown): SecurityDevice | null {
  if (!isObj(raw)) return null
  const id = text(raw.id)
  if (!id) return null
  const platform = PLATFORMS.find((p) => p === raw.platform) ?? 'other'
  return {
    id,
    name: text(raw.name) || id,
    platform,
    os: text(raw.os),
    current: raw.current === true,
    lastSeenAt: timestamp(raw.last_seen_at),
  }
}

/** Эта сессия первой, остальные — по «был в сети» от свежих к старым; без времени — в конец. Исходный массив цел. */
export function sortDevices(devices: readonly SecurityDevice[]): SecurityDevice[] {
  return devices
    .map((d, i) => ({ d, i }))
    .sort((a, b) => {
      if (a.d.current !== b.d.current) return a.d.current ? -1 : 1
      const x = a.d.lastSeenAt ?? -1
      const y = b.d.lastSeenAt ?? -1
      return y - x || a.i - b.i
    })
    .map(({ d }) => d)
}

/** `GET /api/web/devices`: массив устройств. Не массив — `null`; битые строки пропускаем. */
export function readDevices(raw: unknown): SecurityDevice[] | null {
  if (!Array.isArray(raw)) return null
  return sortDevices(raw.map(readDevice).filter((d): d is SecurityDevice => d !== null))
}

export interface SeenTemplates {
  /** «только что» */
  readonly justNow: string
  /** «сегодня в {time}» */
  readonly today: string
  /** «вчера в {time}» */
  readonly yesterday: string
}

/** Меньше этого — «только что». */
export const JUST_NOW_MS = 3 * 60 * 1000

/** Номер календарного дня в часовом поясе: разность двух номеров — число суток между датами. */
function dayNumber(ms: number, timeZone?: string): number {
  const parts = new Intl.DateTimeFormat('en-US', { year: 'numeric', month: 'numeric', day: 'numeric', timeZone }).formatToParts(new Date(ms))
  const pick = (type: string) => Number(parts.find((p) => p.type === type)?.value ?? 0)
  return Date.UTC(pick('year'), pick('month') - 1, pick('day')) / 86_400_000
}

/** «только что» / «сегодня в 14:30» / «вчера в 14:30» / «7 декабря 2026». Время из будущего (часы разошлись) — «только что». */
export function lastSeenLabel(ms: number, now: number, lang: Lang, tpl: SeenTemplates, timeZone?: string): string {
  if (ms > now - JUST_NOW_MS) return tpl.justNow
  const time = new Intl.DateTimeFormat(lang, { hour: '2-digit', minute: '2-digit', timeZone }).format(new Date(ms))
  const ago = dayNumber(now, timeZone) - dayNumber(ms, timeZone)
  if (ago === 0) return tpl.today.replace('{time}', time)
  if (ago === 1) return tpl.yesterday.replace('{time}', time)
  return dayLabel(ms, lang, timeZone)
}

// ---- удаление аккаунта ----

/** Ник из поля совпал с ником аккаунта: без пробелов по краям, без «@» и без учёта регистра — как на сервере. */
export function nickMatches(typed: string, username: string): boolean {
  const want = username.trim().toLowerCase()
  return want !== '' && typed.trim().replace(/^@+/, '').toLowerCase() === want
}

/** Предупреждение про Deep над кнопкой удаления. Только когда идёт своя подписка: пропадёт без возврата, а люди на
 *  местах в ней потеряют Deep. `/me` не говорит, сколько мест занято, поэтому числа нет. Подписки нет или кончилась,
 *  а также место в чужой — пустая строка (терять нечего). `template` — «… Deep до {date} …». */
export function deleteDeepNote(deep: DeepStatus, now: number, lang: Lang, template: string): string {
  if (!deep.deep || deep.via !== 'own' || deep.until === null || deep.until <= now) return ''
  return template.replace('{date}', dayLabel(deep.until, lang))
}
