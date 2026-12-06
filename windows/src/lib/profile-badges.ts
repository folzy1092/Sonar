// Значки профиля: «Dev» стоит у строки @ника, значок подписки Sonar Deep — у большого имени.
// Что написать на значке подписки, решается здесь (ПК-карточка и страница профиля берут отсюда).
// iPhone повторяет те же правила (SonarDeep.swift `deepBadgeText`; ProfileView, ProfileEditView, UserProfileScreen) — менять в обоих местах.
import { PLANS, type Subscription } from './subscription'

/** Подпись значка подписки у имени, `null` — значка нет.
 *  `sub` — подписка человека, если она известна клиенту (свой профиль: `subscriptionOf` без ника, то есть настоящая,
 *  без статуса «Dev»); у друга её нет — только признак `deep` из публичного профиля.
 *  Своя подписка — название тарифа (Ping / Echo / Pod / Fleet); место в чужой, неизвестный тариф, друг — «Deep».
 *  «Dev» — не подписка: без настоящей подписки значка нет. */
export function deepBadgeText(
  sub: Pick<Subscription, 'tier' | 'plan' | 'seat'> | null,
  serverDeep = false,
): string | null {
  if (sub) {
    if (sub.tier !== 'deep') return null
    if (sub.seat) return 'Deep'
    return PLANS.find((p) => p.id === sub.plan)?.name ?? 'Deep'
  }
  return serverDeep ? 'Deep' : null
}
