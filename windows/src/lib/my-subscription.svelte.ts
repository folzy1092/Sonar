// Своя подписка на ПК: из аккаунта (`GET /me` → `subscription`), а без входа — по нику (статус «Dev»). Читать в
// `$derived` / `$effect` — пересчитается, когда `account.refresh()` принесёт новое (например, после оплаты на сайте).
import { account } from './account.svelte'
import { settings } from './settings.svelte'
import { subscriptionOf, type Subscription } from './subscription'

export function mySubscription(): Readonly<Subscription> {
  return subscriptionOf(account.user ?? { username: settings.get('profile.username') })
}

/** Настоящая оплаченная подписка (или место в чужой) — без статуса «Dev» по нику: для значка подписки у имени в профиле. */
export function myPaidSubscription(): Readonly<Subscription> {
  return subscriptionOf({ subscription: account.user?.subscription ?? null })
}
