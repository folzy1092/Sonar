// Вкладка «Профиль» кабинета: чистая логика без DOM и сети — то, что к `GET /api/web/profile` добавляет ряд цифр и
// карточка подписки (Telegram, места, срок Sonar Deep), и подписи к ним. Живая часть — scripts/account.ts.
// Ответам сервера не доверяем: кривое поле — «нет», страница не падает.
import type { Lang } from '../i18n'
import { dayLabel } from './account'
import { NO_DEEP, activeOwn, readDeepStatus, type DeepStatus } from './account-subscription'

export interface Seats {
  /** Отдано действующих мест. */
  readonly used: number
  /** Сколько мест раздаёт тариф. */
  readonly total: number
}

export interface ProfileExtras {
  /** `null` — Telegram не привязан; `username: null` — привязан, но у аккаунта в Telegram нет @имени. */
  readonly telegram: { readonly username: string | null } | null
  /** `null` — своей подписки с местами нет. */
  readonly seats: Seats | null
  readonly deep: DeepStatus
}

const isObj = (v: unknown): v is Record<string, unknown> => typeof v === 'object' && v !== null && !Array.isArray(v)
const count = (v: unknown): number | null => (typeof v === 'number' && Number.isInteger(v) && v >= 0 ? v : null)

/** Telegram, места и подписка из тела `GET /api/web/profile`. Нет поля — «ничего нет». */
export function readProfileExtras(raw: unknown): ProfileExtras {
  const none: ProfileExtras = { telegram: null, seats: null, deep: NO_DEEP }
  if (!isObj(raw)) return none
  const user = isObj(raw.user) ? raw.user : {}

  let telegram: ProfileExtras['telegram'] = null
  if (isObj(user.telegram)) {
    const name = typeof user.telegram.username === 'string' ? user.telegram.username.trim().replace(/^@/, '') : ''
    telegram = { username: name || null }
  }

  let seats: Seats | null = null
  if (isObj(raw.seats)) {
    const total = count(raw.seats.total)
    const used = count(raw.seats.used)
    if (total !== null && total > 0 && used !== null) seats = { used: Math.min(used, total), total }
  }

  return { telegram, seats, deep: readDeepStatus(user.subscription) }
}

/** «1 из 2». `template` — переведённое «{used} из {total}». */
export function seatsLabel(seats: Seats, template: string): string {
  return template.replace('{used}', String(seats.used)).replace('{total}', String(seats.total))
}

/** «@name», «Привязан» (нет @имени) или «Не привязан». */
export function telegramLabel(telegram: ProfileExtras['telegram'], linkedNoName: string, notLinked: string): string {
  if (!telegram) return notLinked
  return telegram.username ? `@${telegram.username}` : linkedNoName
}

export interface SubscriptionTemplates {
  /** «до {date}» */
  readonly until: string
  /** «Место в подписке друга до {date}» */
  readonly seat: string
  /** «Не подключена» */
  readonly none: string
}

export type SubscriptionAction = 'renew' | 'connect'

export interface SubscriptionCard {
  /** Вторая строка карточки под названием. */
  readonly line: string
  /** Кнопка: продлить свою подписку или подключить; `null` — кнопки нет (оплата выключена на сервере). */
  readonly action: SubscriptionAction | null
}

/** Карточка подписки. Продлить можно только свою подписку; место в чужой и «подписки нет» — «Подключить».
 *  Оплата выключена на сервере — кнопки нет совсем (как во вкладке «Подписка»). */
export function subscriptionCard(
  status: DeepStatus,
  now: number,
  lang: Lang,
  paymentsEnabled: boolean,
  tpl: SubscriptionTemplates,
  timeZone?: string,
): SubscriptionCard {
  const own = activeOwn(status, now)
  if (own) return { line: tpl.until.replace('{date}', dayLabel(own.until, lang, timeZone)), action: paymentsEnabled ? 'renew' : null }
  if (status.deep && status.via === 'seat' && status.until !== null && status.until > now)
    return { line: tpl.seat.replace('{date}', dayLabel(status.until, lang, timeZone)), action: paymentsEnabled ? 'connect' : null }
  return { line: tpl.none, action: paymentsEnabled ? 'connect' : null }
}
