// /pay: почему кнопка «Перейти к оплате» неактивна — чистая логика без DOM и сети (живая часть — scripts/pay.ts).
// Своя подписка известна только вошедшему и только про его же ник: чужой ник ничего не раскрывает, тут причины нет —
// если сервер откажет (plan_lower), ответ покажется как ошибка. Правило «тариф ниже нельзя» — `isPlanLocked`
// (кабинет) и сервер `payments._check_not_lower`; здесь только переиспользуем.
import { NO_DEEP, activeOwn, isPlanLocked, type AccountSession, type DeepStatus } from './account-subscription'
import { normalizeUsername, type PlanId } from './plans'

export type BlockReason =
  | { readonly kind: 'user' }
  | { readonly kind: 'agree' }
  /** Тариф ниже идущей своей подписки: `plan` — текущий, `until` — когда кончится, мс. */
  | { readonly kind: 'lower'; readonly plan: PlanId; readonly until: number }

export interface BlockInput {
  /** Ник из поля (уже без «@»). */
  readonly username: string
  readonly agreed: boolean
  readonly plan: PlanId
  /** Вошедший и его подписка; `null` — не вошёл или `/api/web/me` не ответил. */
  readonly viewer: AccountSession | null
  readonly now: number
}

const same = (a: string, b: string): boolean => {
  const x = normalizeUsername(a)
  return x !== '' && x === normalizeUsername(b)
}

/** Подписка вошедшего, если в поле его ник; чужой ник, пустое поле, «не вошёл» — `NO_DEEP`. */
export function ownStatus(username: string, viewer: AccountSession | null): DeepStatus {
  return viewer !== null && same(username, viewer.username) ? viewer.deep : NO_DEEP
}

/** Одна причина, по которой оплату открыть нельзя; `null` — можно. Порядок: ник, согласие, тариф ниже своего. */
export function blockReason(input: BlockInput): BlockReason | null {
  if (!normalizeUsername(input.username)) return { kind: 'user' }
  if (!input.agreed) return { kind: 'agree' }
  const status = ownStatus(input.username, input.viewer)
  if (isPlanLocked(input.plan, status, input.now)) {
    const own = activeOwn(status, input.now)
    if (own) return { kind: 'lower', plan: own.plan.id, until: own.until }
  }
  return null
}
