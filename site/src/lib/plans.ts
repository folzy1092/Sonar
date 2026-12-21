// Тарифы Sonar Deep для страницы /pay. Источник — data/plans.json (зеркало приложения).
import data from '../../data/plans.json'

export type PlanId = 'ping' | 'echo' | 'pod' | 'fleet'
export type PeriodId = '1m' | '3m' | '6m' | '12m'

export interface Plan {
  readonly id: PlanId
  readonly name: string
  readonly seats: number
  readonly monthly: number
}

export interface Period {
  readonly id: PeriodId
  readonly months: number
  readonly discount: number
}

export const SBP_BUYER_PERCENT = data.sbp_buyer_percent
export const PLANS = data.plans as readonly Plan[]
export const PERIODS = data.periods as readonly Period[]
export const PERKS: readonly string[] = data.perks
// Только для проверки согласованности тестовых чисел. Доступность оплаты не включает пределы.
export const FREE_LIMITS = data.free_limits
export const PAYMENT_PROVIDERS: readonly string[] = data.payment_providers

export const DEFAULT_PLAN: PlanId = 'ping'
export const DEFAULT_PERIOD: PeriodId = '1m'

/** Как на сервере (`accounts.LOGIN_RE`): латиница в нижнем регистре, цифры, «_» и точка, 3–32 знака. */
export const USERNAME_RE = /^[a-z0-9_.]{3,32}$/

const ROUND_TO = 5

/** Цена за весь срок, ₽: месяц — как есть, дольше — со скидкой, вниз до 5 ₽ (как `subscription.ts`). */
export function price(plan: Plan, period: Period): number {
  if (period.months === 1) return plan.monthly
  const raw = plan.monthly * period.months * (1 - period.discount)
  return Math.max(ROUND_TO, Math.floor(raw / ROUND_TO) * ROUND_TO)
}

/** Сколько выходит в месяц при оплате за срок, ₽ — вверх до рубля: не обещаем меньше, чем спишется. */
export function perMonth(plan: Plan, period: Period): number {
  return Math.ceil(price(plan, period) / period.months)
}

const YEAR_MONTHS = 12

/** Самая низкая цена месяца при оплате за год — для «от … в месяц при оплате за год». */
export function lowestMonthly(): number {
  const year = PERIODS.find((period) => period.months === YEAR_MONTHS)
  if (!year) throw new Error('plans.json: нет срока на 12 месяцев')
  return Math.min(...PLANS.map((plan) => perMonth(plan, year)))
}

/** Скидка в процентах от помесячной оплаты — по итоговой цене. */
export function savedPercent(plan: Plan, period: Period): number {
  if (period.months === 1) return 0
  return Math.round((1 - price(plan, period) / (plan.monthly * period.months)) * 100)
}

/** «1 799 ₽» — тонкий пробел между тысячами, одинаково на всех языках сайта. */
function digits(n: number): string {
  return String(n).replace(/\B(?=(\d{3})+(?!\d))/g, ' ')
}

export function rub(n: number): string {
  return digits(n) + ' ₽'
}

/** Цена тарифа в целых рублях. Доля покупателя прибавляется только к итогу СБП. */
export function checkoutTotal(base: number, method?: string): string {
  if (method !== 'sbp') return rub(base)
  const kopecks = base * (100 + SBP_BUYER_PERCENT)
  return `${digits(Math.floor(kopecks / 100))},${String(kopecks % 100).padStart(2, '0')} ₽`
}

/** Убирает «@» и пробелы, приводит к нижнему регистру; неверное имя → пустая строка. */
export function normalizeUsername(raw: string | null | undefined): string {
  const name = (raw ?? '').trim().replace(/^@+/, '').toLowerCase()
  return USERNAME_RE.test(name) ? name : ''
}

export interface PaySelection {
  readonly plan: PlanId
  readonly period: PeriodId
  readonly username: string
}

const planIds = new Set<string>(PLANS.map((p) => p.id))
const periodIds = new Set<string>(PERIODS.map((p) => p.id))

/** Читает `?plan=&period=&u=` — неизвестное заменяется значениями по умолчанию. */
export function parsePayQuery(search: string): PaySelection {
  const q = new URLSearchParams(search)
  const plan = (q.get('plan') ?? '').toLowerCase()
  const period = (q.get('period') ?? '').toLowerCase()
  return {
    plan: planIds.has(plan) ? (plan as PlanId) : DEFAULT_PLAN,
    period: periodIds.has(period) ? (period as PeriodId) : DEFAULT_PERIOD,
    username: normalizeUsername(q.get('u')),
  }
}

/** Обратно в строку запроса — для `history.replaceState`, чтобы ссылкой можно было поделиться. */
export function payQuery(sel: PaySelection): string {
  const q = new URLSearchParams({ plan: sel.plan, period: sel.period })
  if (sel.username) q.set('u', sel.username)
  return `?${q}`
}

export function findPlan(id: PlanId): Plan {
  return PLANS.find((p) => p.id === id) ?? PLANS[0]
}

export function findPeriod(id: PeriodId): Period {
  return PERIODS.find((p) => p.id === id) ?? PERIODS[0]
}
