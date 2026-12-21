// Вкладка «Подписка» кабинета (docs/WEB_ACCOUNT.md Э3): чистая логика без DOM и сети — разбор `user.subscription` из
// `GET /api/web/me`, какие тарифы закрыты, строка контекста, подпись плашки. Живая часть — scripts/account-subscription.ts.
// Ответам сервера не доверяем: кривое поле — «подписки нет», страница не падает.
import type { Lang } from '../i18n'
import { dayLabel, readUser } from './account'
import { DEFAULT_PLAN, PLANS, findPlan, price, checkoutTotal, type Period, type Plan, type PlanId } from './plans'

export type DeepVia = 'own' | 'seat'

export interface DeepStatus {
  readonly deep: boolean
  readonly plan: PlanId | null
  /** Когда кончается, мс. */
  readonly until: number | null
  /** `own` — своя подписка, `seat` — место в чужой. */
  readonly via: DeepVia | null
}

export const NO_DEEP: DeepStatus = { deep: false, plan: null, until: null, via: null }

const planIds = new Set<string>(PLANS.map((p) => p.id))

const isObj = (v: unknown): v is Record<string, unknown> => typeof v === 'object' && v !== null && !Array.isArray(v)

/** `user.subscription` из `/api/web/me`: подписка без срока или без известного тарифа за подписку не считается. */
export function readDeepStatus(raw: unknown): DeepStatus {
  if (!isObj(raw) || raw.deep !== true) return NO_DEEP
  const until = typeof raw.until === 'number' && Number.isFinite(raw.until) ? raw.until : null
  const plan = typeof raw.plan === 'string' && planIds.has(raw.plan) ? (raw.plan as PlanId) : null
  const via = raw.via === 'own' || raw.via === 'seat' ? raw.via : null
  if (until === null || via === null) return NO_DEEP
  return { deep: true, plan, until, via }
}

export interface AccountSession {
  readonly username: string
  readonly deep: DeepStatus
}

/** Тело `GET /api/web/me`: ник и подписка. Без ника сессии нет. */
export function readAccountSession(raw: unknown): AccountSession | null {
  if (!isObj(raw)) return null
  const user = readUser(raw.user)
  if (!user) return null
  const deep = isObj(raw.user) ? readDeepStatus(raw.user.subscription) : NO_DEEP
  return { username: user.username, deep }
}

/** Своя подписка, которая ещё идёт. Место в чужой подписке сюда не входит — сервер его тоже не считает. */
export function activeOwn(status: DeepStatus, now: number): { plan: Plan; until: number } | null {
  if (!status.deep || status.via !== 'own' || status.plan === null || status.until === null) return null
  if (status.until <= now) return null
  return { plan: findPlan(status.plan), until: status.until }
}

/** Тариф закрыт, если мест в нём меньше, чем в идущей своей подписке. Тот же и больший — открыты. */
export function isPlanLocked(id: PlanId, status: DeepStatus, now: number): boolean {
  const own = activeOwn(status, now)
  return own !== null && findPlan(id).seats < own.plan.seats
}

export function hasLockedPlans(status: DeepStatus, now: number): boolean {
  return PLANS.some((p) => isPlanLocked(p.id, status, now))
}

/** С какого тарифа начать: с текущего (продлить), нет подписки — с тарифа по умолчанию. */
export function startingPlan(status: DeepStatus, now: number): PlanId {
  return activeOwn(status, now)?.plan.id ?? DEFAULT_PLAN
}

/** Выбор, который закрыт, заменяется стартовым; открытый остаётся. */
export function allowedPlan(id: PlanId, status: DeepStatus, now: number): PlanId {
  return isPlanLocked(id, status, now) ? startingPlan(status, now) : id
}

export interface ContextTemplates {
  /** «Sonar Deep {plan} до {date}» */
  readonly own: string
  /** «Место в подписке друга до {date}» */
  readonly seat: string
  /** «Подписки нет» */
  readonly none: string
}

/** Строка над тарифами: своя подписка, место в чужой или «подписки нет». */
export function contextLine(status: DeepStatus, now: number, lang: Lang, tpl: ContextTemplates): string {
  if (!status.deep || status.until === null || status.until <= now) return tpl.none
  const date = dayLabel(status.until, lang)
  if (status.via === 'seat') return tpl.seat.replace('{date}', date)
  if (status.plan === null) return tpl.none
  return tpl.own.replace('{plan}', findPlan(status.plan).name).replace('{date}', date)
}

/** Плашка снизу: «Echo · 1 месяц · 285 ₽». `periodLabel` — уже переведённое «1 месяц». */
export function summaryLine(plan: Plan, period: Period, periodLabel: string, method?: string): string {
  return [plan.name, periodLabel, checkoutTotal(price(plan, period), method)].join(' · ')
}

/** Подпись кнопки: «Оплатить 285 ₽». */
export function payLabel(template: string, plan: Plan, period: Period, method?: string): string {
  return template.replace('{price}', checkoutTotal(price(plan, period), method))
}

const ORDER_ERRORS = [
  'plan_lower',
  'bad_method',
  'agree_required',
  'bad_plan',
  'too_expensive',
  'too_many_orders',
  'payments_off',
  'user_not_found',
] as const
export type OrderErrorKey = (typeof ORDER_ERRORS)[number] | 'generic'

/** Код ошибки `POST /api/pay/orders` → ключ подписи; незнакомый код — общая ошибка. */
export function orderErrorKey(code: string): OrderErrorKey {
  return (ORDER_ERRORS as readonly string[]).includes(code) ? (code as OrderErrorKey) : 'generic'
}
