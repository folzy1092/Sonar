// Своя подписка на ПК: из аккаунта (`GET /me` → `subscription`) с проверкой подписи сервера (`subscription-signature.ts`);
// статус «Dev» — флаг аккаунта с сервера, не ник. Без входа — бесплатная. Читать в `$derived` / `$effect` — пересчитается,
// когда `account.refresh()` принесёт новое (например, после оплаты на сайте).
// `mySubscription()` — ЭФФЕКТИВНЫЕ права (с режимом «Тестировать как бесплатный пользователь», `lib/access.ts`): по ним
// работают замки и действия. Настоящие права (значок «Dev», инструменты разработчика, экран подписки) — `myRealSubscription()`.
import { account } from './account.svelte'
import { accessBasis, canTestFree, effectiveSubscription, paymentsOpen, quotasOn, testFreeActive, type AccessBasis } from './access'
import { freeTest } from './free-test.svelte'
import { t } from './i18n.svelte'
import { subscriptionOf, type Subscription } from './subscription'

/** Настоящая подписка аккаунта, без режима тестирования. */
export function myRealSubscription(): Readonly<Subscription> {
  return subscriptionOf(account.user ? { id: account.user.id, subscription: account.user.subscription ?? null } : null)
}

const signedIn = (): boolean => !!account.user

/** Права, по которым работает приложение (замки Deep, пределы, движок звука). */
export function mySubscription(): Readonly<Subscription> {
  return effectiveSubscription(myRealSubscription(), signedIn(), freeTest.activeFor(account.user?.id))
}

/** Настоящая оплаченная подписка (или место в чужой) — без статуса «Dev»: для значка подписки у имени в профиле. */
export function myPaidSubscription(): Readonly<Subscription> {
  return subscriptionOf(account.user ? { id: account.user.id, subscription: account.user.subscription ?? null, paidOnly: true } : null)
}

/** Аккаунт — подтверждённый сервером Dev (настоящий, режим тестирования не влияет). */
export const amDev = (): boolean => myRealSubscription().tier === 'dev'

/** Переключатель «Тестировать как бесплатный пользователь» показывать. */
export const testFreeAvailable = (): boolean => canTestFree(myRealSubscription(), signedIn())

/** Режим тестирования Free сейчас действует. */
export const testFreeOn = (): boolean => testFreeActive(myRealSubscription(), signedIn(), freeTest.activeFor(account.user?.id))

export function setTestFree(on: boolean) {
  if (on) freeTest.enable(account.user)
  else freeTest.disable()
}

/** Почему функции открыты или закрыты (экран подписки). */
export const myAccessBasis = (): AccessBasis => accessBasis(myRealSubscription(), signedIn(), freeTest.activeFor(account.user?.id))

/** Оплата на сервере включена — покупку предлагать. */
export const myPaymentsOpen = (): boolean => paymentsOpen(myRealSubscription(), signedIn())

/** Пределы плейлистов / переноса / кэша действуют сейчас (`quotasOn`: тест Free или включённые владельцем). */
export const myQuotasOn = (): boolean => quotasOn(mySubscription(), testFreeOn())

/** Пометка к отказу по пределу в тесте Free: для настоящих Free предел ещё не включён (docs/DEEP.md). */
export const quotaTestNote = (): string => t('Для всех этот предел ещё не включён — он действует только в режиме тестирования.')

/** Причина отказа в платном действии — для тоста у точки действия. */
export const deepReason = (): string =>
  testFreeOn() ? t('Режим тестирования Free: это только с Sonar Deep') : t('Только с Sonar Deep')
