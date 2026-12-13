// Своя подписка на ПК: из аккаунта (`GET /me` → `subscription`) с проверкой подписи сервера (`subscription-signature.ts`);
// статус «Dev» — флаг аккаунта с сервера, не ник. Без входа — бесплатная. Читать в `$derived` / `$effect` — пересчитается,
// когда `account.refresh()` принесёт новое (например, после оплаты на сайте).
import { account } from './account.svelte'
import { subscriptionOf, type Subscription } from './subscription'

export function mySubscription(): Readonly<Subscription> {
  return subscriptionOf(account.user ? { id: account.user.id, subscription: account.user.subscription ?? null } : null)
}

/** Настоящая оплаченная подписка (или место в чужой) — без статуса «Dev»: для значка подписки у имени в профиле. */
export function myPaidSubscription(): Readonly<Subscription> {
  return subscriptionOf(account.user ? { id: account.user.id, subscription: account.user.subscription ?? null, paidOnly: true } : null)
}
