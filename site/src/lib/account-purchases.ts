// Вкладка «Покупки» кабинета (docs/WEB_ACCOUNT.md Э5): чистая логика без DOM и сети — разбор ответа
// `GET /api/web/purchases` (docs/API.md), подпись «Deep Echo · 1 месяц», сумма, способ оплаты, пометка статуса.
// Живая часть — scripts/account-purchases.ts. Ответам сервера не доверяем: кривая строка выбрасывается, страница не падает.
import { dayLabel } from './account'
import type { Lang } from '../i18n'
import { PLANS, rub, type Plan } from './plans'

export type PurchaseKind = 'order' | 'balance'
export type PurchaseMethod = 'sbp' | 'card' | 'erip' | 'intl_card' | 'crypto' | 'sberpay' | 'balance' | 'other'
/** Пометка у покупки; оплаченная пометки не имеет. */
export type PurchaseNote = 'pending' | 'refunded' | 'disputed'

export interface Purchase {
  readonly id: string
  readonly kind: PurchaseKind
  /** `null` — тариф, которого сайт не знает. */
  readonly plan: Plan | null
  readonly months: number
  readonly amount: number
  readonly currency: string
  readonly method: PurchaseMethod
  readonly note: PurchaseNote | null
  /** Когда создана, мс. */
  readonly createdAt: number
}

export interface PurchasePage {
  readonly items: readonly Purchase[]
  /** Курсор следующей страницы как пришёл с сервера; `null` — страниц больше нет. */
  readonly nextBefore: string | null
}

/** Сколько покупок просить за раз (на сервере 1–50, по умолчанию 20). */
export const PAGE_SIZE = 20

const isObj = (v: unknown): v is Record<string, unknown> => typeof v === 'object' && v !== null && !Array.isArray(v)
const MAX_TIME = 8.64e15

const METHODS: ReadonlySet<string> = new Set(['sbp', 'card', 'erip', 'intl_card', 'crypto', 'sberpay', 'balance'])

/** Способ оплаты: пусто (выбран на форме Platega) и незнакомое — `other`. */
export function readMethod(raw: unknown): PurchaseMethod {
  return typeof raw === 'string' && METHODS.has(raw) ? (raw as PurchaseMethod) : 'other'
}

/** Статус заказа → пометка. `paid` и незнакомое пометки не получают: вместо выдуманной подписи — тишина. */
export function readNote(raw: unknown): PurchaseNote | null {
  if (raw === 'pending') return 'pending'
  if (raw === 'refunded') return 'refunded'
  if (raw === 'chargeback' || raw === 'disputed') return 'disputed'
  return null
}

function readPurchase(raw: unknown): Purchase | null {
  if (!isObj(raw)) return null
  const id = typeof raw.id === 'string' ? raw.id.trim() : ''
  if (!id) return null
  const kind = raw.kind === 'order' || raw.kind === 'balance' ? raw.kind : null
  if (kind === null) return null
  const createdAt = raw.created_at
  if (typeof createdAt !== 'number' || !Number.isFinite(createdAt) || createdAt <= 0 || createdAt >= MAX_TIME) return null
  const amount = raw.amount
  if (typeof amount !== 'number' || !Number.isFinite(amount) || amount < 0) return null
  const months = typeof raw.months === 'number' && Number.isInteger(raw.months) && raw.months > 0 ? raw.months : 0
  const currency = typeof raw.currency === 'string' && raw.currency.trim() ? raw.currency.trim().toUpperCase() : 'RUB'
  return {
    id,
    kind,
    plan: PLANS.find((p) => p.id === raw.plan) ?? null,
    months,
    amount,
    currency,
    method: kind === 'balance' ? 'balance' : readMethod(raw.method),
    note: kind === 'balance' ? null : readNote(raw.status),
    createdAt,
  }
}

/** Тело `GET /api/web/purchases`: `{items, next_before}`. Не тот вид — `null` (ошибка загрузки), строки с мусором пропускаются. */
export function readPurchasePage(raw: unknown): PurchasePage | null {
  if (!isObj(raw) || !Array.isArray(raw.items)) return null
  const items = raw.items.flatMap((x) => {
    const p = readPurchase(x)
    return p ? [p] : []
  })
  const next = typeof raw.next_before === 'string' ? raw.next_before : ''
  return { items, nextBefore: next === '' ? null : next }
}

/** Добавляет страницу к уже показанному, повтор по `id` (курсор мог сдвинуться) выбрасывает. */
export function mergePurchases(shown: readonly Purchase[], more: readonly Purchase[]): Purchase[] {
  const seen = new Set(shown.map((p) => p.id))
  return [...shown, ...more.filter((p) => !seen.has(p.id))]
}

/** Строка запроса страницы: первая — без `before`, следующая — с курсором как есть. */
export function purchasesQuery(before: string | null, limit = PAGE_SIZE): string {
  const q = new URLSearchParams({ limit: String(limit) })
  if (before !== null) q.set('before', before)
  return `?${q}`
}

/** Срок прописью: готовая подпись для 1 / 3 / 6 / 12, любой другой — «{n} мес.». */
export interface TermLabels {
  /** Ключ — число месяцев. */
  readonly known: Readonly<Record<string, string>>
  /** «{n} мес.» */
  readonly other: string
}

export function termLabel(months: number, labels: TermLabels): string {
  return labels.known[String(months)] ?? labels.other.replace('{n}', String(months))
}

/** «Deep Echo · 1 месяц». Неизвестный тариф или срок пропускаются; совсем пусто — «Sonar Deep». */
export function purchaseTitle(p: Purchase, labels: TermLabels): string {
  const parts = [p.plan ? `Deep ${p.plan.name}` : '', p.months > 0 ? termLabel(p.months, labels) : ''].filter(Boolean)
  return parts.length > 0 ? parts.join(' · ') : 'Sonar Deep'
}

/** «425 ₽»; не рубли — «12 USD»; копейки показываются, только если они есть. */
export function amountLabel(p: Pick<Purchase, 'amount' | 'currency'>): string {
  const whole = Math.floor(p.amount)
  const cents = Math.round((p.amount - whole) * 100)
  const number = rub(whole).replace(/\s*₽$/, '')
  const fraction = cents === 0 ? '' : `.${String(cents).padStart(2, '0')}`
  return `${number}${fraction} ${p.currency === 'RUB' ? '₽' : p.currency}`
}

/** Дата покупки по языку страницы: «7 декабря 2026». */
export function purchaseDate(p: Pick<Purchase, 'createdAt'>, lang: Lang, timeZone?: string): string {
  return dayLabel(p.createdAt, lang, timeZone)
}
