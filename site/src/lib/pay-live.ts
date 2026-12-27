// Живая оплата на /pay: включена ли она (`GET /api/config` → `payments`), заказ (`POST /api/pay/orders`) и его статус
// после возврата с формы Platega (`GET /api/pay/orders/<id>`). Сервер сам считает сумму; сайт её только показывает.
// Договор — docs/API.md «Оплата и Sonar Deep». Ключи способов — `payments.METHODS` в server/sonar/payments.py.

import { normalizeUsername } from './plans'
import { readWho } from './header-session'

/** Ник для поля на /pay: из `?u=` (адрес важнее), иначе из cookie `sonar_who` (вошедший в кабинет), иначе пусто.
 *  Оба пути — через `normalizeUsername`: правила ника одни. Кривой `?u=` не мешает взять ник из cookie. */
export function pickUsername(search: string, cookieHeader: string): string {
  return normalizeUsername(new URLSearchParams(search).get('u')) || normalizeUsername(readWho(cookieHeader))
}

/** Способы оплаты на сайте — только СБП и криптовалюта (решение владельца 2026-12-15). Остальные ключи от сервера отбрасываются. */
export const METHOD_KEYS = ['sbp', 'crypto'] as const
export type MethodKey = (typeof METHOD_KEYS)[number]

export interface PayMethod {
  readonly id: number
  readonly key: MethodKey
}

export interface PaymentsLive {
  readonly enabled: boolean
  readonly methods: readonly PayMethod[]
}

export const PAYMENTS_OFF: PaymentsLive = { enabled: false, methods: [] }

const known = new Set<string>(METHOD_KEYS)

/** Разбор `/api/config`: нет блока или кривой — оплата выключена; неизвестные и снятые способы (карты и т. п.) отбрасываются. */
export function readPayments(config: unknown): PaymentsLive {
  if (!config || typeof config !== 'object') return PAYMENTS_OFF
  const raw = (config as Record<string, unknown>).payments
  if (!raw || typeof raw !== 'object') return PAYMENTS_OFF
  const p = raw as Record<string, unknown>
  if (p.enabled !== true || !Array.isArray(p.methods)) return PAYMENTS_OFF
  const methods = p.methods.flatMap((m): PayMethod[] => {
    if (!m || typeof m !== 'object') return []
    const { id, key } = m as Record<string, unknown>
    return Number.isInteger(id) && typeof key === 'string' && known.has(key) ? [{ id: id as number, key: key as MethodKey }] : []
  })
  // сервер включил только способы, которых сайт не показывает (карты и т. п.) — для сайта оплата выключена: «Скоро»
  return methods.length ? { enabled: true, methods } : PAYMENTS_OFF
}

// Заказ и действующая подписка — разные вещи. Сверяем ID, не ник покупателя:
// подарочный заказ может принадлежать иному получателю.
export type OrderView =
  | { readonly state: 'paid'; readonly username: string; readonly until: number }
  | { readonly state: 'receipt' | 'disputed' | 'pending' | 'failed' | 'returned' | 'support' | 'unknown' | 'login' }

export function readOrder(raw: unknown, order: string, now = Date.now()): OrderView | null {
  if (!raw || typeof raw !== 'object') return null
  const o = raw as Record<string, unknown>
  if (typeof o.status !== 'string') return null
  if (o.id !== order) return { state: 'unknown' }
  switch (o.status) {
    case 'paid': {
      const username = typeof o.username === 'string' ? normalizeUsername(o.username) : ''
      const until = o.deep_until
      if (!username || typeof until !== 'number' || !Number.isSafeInteger(until) ||
          until <= now || !Number.isFinite(new Date(until).getTime())) return { state: 'receipt' }
      return { state: 'paid', username, until }
    }
    case 'disputed': return { state: 'disputed' }
    case 'canceled':
    case 'failed': return { state: 'failed' }
    case 'refunded':
    case 'chargeback': return { state: 'returned' }
    case 'mismatch': return { state: 'support' }
    default: return { state: 'pending' }
  }
}

/** Не удаляем локальную попытку, если заказ спорный, не найден или требует сверки. */
export function isFinalReceipt(view: OrderView): boolean {
  return view.state === 'paid' || view.state === 'receipt' || view.state === 'failed' || view.state === 'returned'
}

/** Номер заказа из `?order=` — тот, что сервер выдал (`p_` + base64url), иначе пусто. */
export function orderFromQuery(search: string): string {
  const id = new URLSearchParams(search).get('order') ?? ''
  return /^p_[A-Za-z0-9_-]{16,40}$/.test(id) ? id : ''
}

/** Сколько раз и как часто спрашивать статус после возврата с формы (вебхук обычно приходит за секунды). */
export const POLL_MS = 3000
export const POLL_TRIES = 40

/** Временный отказ не расходует заказ: следующая попытка читает тот же статус. */
export async function pollOrder(read: () => Promise<OrderView | null>): Promise<OrderView | null> {
  let last: OrderView | null = null
  for (let attempt = 0; attempt < POLL_TRIES; attempt++) {
    const view = await read().catch(() => null)
    if (view) {
      last = view
      if (view.state !== 'pending') return view
    }
    if (attempt + 1 < POLL_TRIES) await new Promise((done) => setTimeout(done, POLL_MS))
  }
  return last
}

export interface OrderRequest {
  readonly username: string
  readonly plan: string
  readonly period: string
  /** Номер способа из `/api/config` — выбор обязателен, сервер на пустой отвечает `bad_method`. */
  readonly method: number
  readonly lang: string
}

/** Тело `POST /api/pay/orders`: согласие ставит только отмеченная галочка — без неё кнопка не активна. */
export function orderBody(req: OrderRequest): string {
  return JSON.stringify({ ...req, agree: true })
}
