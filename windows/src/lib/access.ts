// Эффективные права и их основание (docs/SONAR_PARALLEL_PLAYER_MIX_DEEP.md «G»): одна чистая функция над настоящей
// подпиской (`subscriptionOf`) и режимом «Тестировать как бесплатный пользователь». Через неё идут и экран, и действия:
// `mySubscription()` уже отдаёт результат `effectiveSubscription`, поэтому движок звука, пульт, плейлисты и перенос
// видят тест Free без своих правок. Режим включает только подтверждённый сервером Dev (флаг `dev` в подписанном `/me`).
import { deepLocked, FREE_LIMITS, FREE_REMOTE_DEVICES, FREE_SUBSCRIPTION, type Subscription } from './subscription'

/** Почему функции открыты или закрыты — для экрана подписки, отдельно от оплаты. */
export type AccessBasis = 'paid' | 'seat' | 'dev' | 'test-free' | 'payments-off' | 'guest' | 'free'

/** Включить тест Free можно только настоящему Dev из проверенного `/me` (не по нику и не без входа). */
export const canTestFree = (real: Readonly<Subscription>, signedIn: boolean): boolean => signedIn && real.tier === 'dev'

/** Режим действует: включён и аккаунт по-прежнему подтверждённый Dev. */
export const testFreeActive = (real: Readonly<Subscription>, signedIn: boolean, on: boolean): boolean =>
  on && canTestFree(real, signedIn)

/** Права, по которым работает приложение: в тесте Free — бесплатный Sonar с включёнными пределами и замками, даже
 *  если оплата на сервере выключена или у Dev есть настоящая Deep. Иначе — настоящие права без изменений. */
export function effectiveSubscription(real: Readonly<Subscription>, signedIn: boolean, testFree: boolean): Readonly<Subscription> {
  return testFreeActive(real, signedIn, testFree) ? { ...FREE_SUBSCRIPTION, enforced: true } : real
}

/** Основание доступа: тест Free → Dev → место в чужой → оплаченная → платежи выключены → гость → Free. */
export function accessBasis(real: Readonly<Subscription>, signedIn: boolean, testFree: boolean): AccessBasis {
  if (testFreeActive(real, signedIn, testFree)) return 'test-free'
  if (real.tier === 'dev') return 'dev'
  if (real.tier === 'deep') return real.seat ? 'seat' : 'paid'
  if (!signedIn) return 'guest'
  return real.enforced ? 'free' : 'payments-off'
}

/** Ключи перевода основания (t). */
export const BASIS_TEXT: Record<AccessBasis, string> = {
  paid: 'Оплаченная подписка',
  seat: 'Место в подписке',
  dev: 'Dev',
  'test-free': 'Режим тестирования Free',
  'payments-off': 'Платежи выключены — ограничения сняты',
  guest: 'Без входа — ограничения не действуют',
  free: 'Бесплатный Sonar',
}

/** Предлагать покупку: оплата включена (`limits` в подписанном `/me`). Выключена — покупку не предлагаем; без входа
 *  сервер о платежах не сказал — кнопку не прячем (сайт сам попросит войти). */
export const paymentsOpen = (real: Readonly<Subscription>, signedIn: boolean): boolean => !signedIn || real.enforced

/** Пределы плейлистов / переноса / кэша для настоящих Free — ждут решения владельца (docs/DEEP.md); в режиме теста Free
 *  действуют всегда. Менять в трёх местах: здесь, iPhone `SonarDeep.freeQuotasLive`, Android `DeepAccess.FREE_QUOTAS_LIVE`. */
export const FREE_QUOTAS_LIVE = false

/** Действуют ли сейчас пределы плейлистов / переноса / кэша: тест Free — всегда; иначе — только с [FREE_QUOTAS_LIVE],
 *  при включённой оплате и без Deep. Замки реверба, пространства, пульта и сведения от этого не зависят (`deepLocked`). */
export const quotasOn = (sub: Readonly<Subscription>, testing: boolean, live = FREE_QUOTAS_LIVE): boolean =>
  testing || (live && sub.enforced && !sub.unlimited)

/** Размер кэша треков можно выбрать: при действующих пределах ([quotasOn]) — не больше `FREE_LIMITS.cache_mb`.
 *  Сохранённый размер не урезается, старый кэш остаётся на месте. Лимит новых записей — отдельно. */
export const cacheChoiceAllowed = (mb: number, sub: Readonly<Subscription>, testing = false): boolean =>
  !quotasOn(sub, testing) || mb <= FREE_LIMITS.cache_mb

/** Temporary admission cap: no LRU cleanup just because Free test was enabled. */
export const cacheAdmissionLimit = (sub: Readonly<Subscription>, testing: boolean): number | null =>
  quotasOn(sub, testing) ? FREE_LIMITS.cache_mb : null

/** Admission limit for new paired devices on the Windows host, not account device licences. */
export const remotePairLimit = (sub: Readonly<Subscription>): number | null =>
  deepLocked(sub) ? FREE_REMOTE_DEVICES : null
