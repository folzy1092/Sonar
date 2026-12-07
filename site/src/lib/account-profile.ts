// Вкладка «Профиль» кабинета: чистая логика без DOM и сети — то, что к `GET /api/web/profile` добавляет ряд цифр и
// карточка подписки (Telegram, места, срок Sonar Deep), и подписи к ним; блок «Приглашения» (`GET /api/web/referral`,
// QR ссылки, «Поделиться»). Живая часть — scripts/account.ts и scripts/account-referral.ts.
// Ответам сервера не доверяем: кривое поле — «нет», страница не падает.
import type { Lang } from '../i18n'
import { dayLabel } from './account'
import { NO_DEEP, activeOwn, readDeepStatus, type DeepStatus } from './account-subscription'
import { isRefCode } from './header-session'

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

// ---- «Приглашения» ----

export interface Referral {
  readonly code: string
  /** Ссылка на сайт `https://try-sonar.ru/?ref=<код>` — её копируют, шарят и кодируют в QR. */
  readonly link: string
  readonly invited: number
  /** Из приглашённых — с хотя бы одной оплатой. */
  readonly paid: number
  /** Реферальный баланс, ₽. */
  readonly balance: number
}

const SITE_ORIGIN = 'https://try-sonar.ru'

/** Ссылка из ответа годится, если это https-адрес нашего сайта (тот, где открыт кабинет, или `try-sonar.ru`) с тем же
 *  `ref`; иначе строим свою — в QR и «Поделиться» чужой адрес не попадёт. */
function inviteLink(raw: unknown, code: string): string {
  if (typeof raw === 'string') {
    try {
      const url = new URL(raw)
      const here = typeof location !== 'undefined' ? location.origin : ''
      const ours = url.origin === SITE_ORIGIN || (here !== '' && url.origin === here)
      if (url.protocol === 'https:' && ours && url.searchParams.get('ref') === code) return url.href
    } catch {
      // не адрес — строим свой
    }
  }
  return `${SITE_ORIGIN}/?ref=${code}`
}

/** Тело `GET /api/web/referral`. Нет кода или он не того вида — `null` (блок покажет ошибку); цифры-мусор — 0. */
export function readReferral(raw: unknown): Referral | null {
  if (!isObj(raw) || !isRefCode(raw.code)) return null
  const code = raw.code
  const balance = typeof raw.balance === 'number' && Number.isFinite(raw.balance) && raw.balance > 0 ? raw.balance : 0
  return {
    code,
    link: inviteLink(raw.link, code),
    invited: count(raw.invited) ?? 0,
    paid: count(raw.paid) ?? 0,
    balance,
  }
}

/** «1 250 ₽», «99,5 ₽» — по правилам языка страницы; копейки только когда они есть. */
export function rublesLabel(amount: number, lang: Lang): string {
  const n = Number.isFinite(amount) ? amount : 0
  return `${new Intl.NumberFormat(lang, { maximumFractionDigits: 2 }).format(n)}\u00a0₽`
}

/** Контуры тёмных модулей QR одним SVG-путём: по одной полосе на подряд идущие модули строки. `size` — сторона в
 *  модулях (viewBox `0 0 size size`), `border` — свободное поле вокруг. Матрицу даёт `encode()` из `uqr`. */
export function qrPath(matrix: readonly (readonly boolean[])[], border = 4): { size: number; d: string } {
  const side = matrix.length
  const parts: string[] = []
  matrix.forEach((row, y) => {
    let x = 0
    while (x < row.length) {
      if (!row[x]) {
        x++
        continue
      }
      const start = x
      while (x < row.length && row[x]) x++
      parts.push(`M${start + border} ${y + border}h${x - start}v1h-${x - start}z`)
    }
  })
  return { size: side + border * 2, d: parts.join('') }
}

export type ShareResult = 'shared' | 'copied' | 'cancelled' | 'failed'

export interface ShareEnv {
  /** `navigator.share`, если он есть. */
  readonly share?: (data: { title?: string; url: string }) => Promise<void>
  readonly copy: (text: string) => Promise<void>
}

/** «Поделиться»: окно шаринга ОС, где оно есть, иначе копирование. Закрыл окно (`AbortError`) — не ошибка. Окно не
 *  открылось по другой причине — пробуем скопировать. */
export async function shareLink(url: string, title: string, env: ShareEnv): Promise<ShareResult> {
  if (env.share) {
    try {
      await env.share({ title, url })
      return 'shared'
    } catch (err) {
      if (err instanceof Error && err.name === 'AbortError') return 'cancelled'
    }
  }
  try {
    await env.copy(url)
    return 'copied'
  } catch {
    return 'failed'
  }
}
