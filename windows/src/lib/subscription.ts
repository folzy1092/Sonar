// Подписка Sonar Deep (решение владельца 2026-11-18): в приложении выбирают тариф и срок, оплата — на сайте
// (`try-sonar.ru/pay`). Тарифы по числу мест, по теме глубины: Ping (только ты) ·
// Echo (ты + 1) · Pod (ты + 2, «стая») · Fleet (ты + 3, «флотилия»).
// Платно — только функции Sonar, не доступ к музыке (CLAUDE.md). Цены — ЧЕРНОВИК: владелец их ещё не
// утверждал; зеркало — `site/src/data/plans.json` (тест сайта сверяет).
// Помесячные цены утвердил владелец 2026-11-18; скидки за срок — черновик.
import { SITE_URL } from './site'
import { verifiedSubscription } from './subscription-signature'

export type PlanId = 'ping' | 'echo' | 'pod' | 'fleet'

/** Название подписки (бренд, не переводится). */
export const SUB_NAME = 'Sonar Deep'
export type PeriodId = '1m' | '3m' | '6m' | '12m'

export interface Plan {
  id: PlanId
  name: string
  /** Сколько аккаунтов: ты и ещё N − 1. */
  seats: number
  /** Цена за месяц при оплате помесячно, ₽. */
  monthly: number
}

export interface Period {
  id: PeriodId
  months: number
  /** Скидка за срок, доля (0.25 = −25 %). */
  discount: number
}

export const PLANS: readonly Plan[] = [
  // Цены владельца: с 2026-11-22 ×1,5 (одно место — 150 ₽; запас под акции, чтобы скидка не выглядела как «подписка за 30 ₽»),
  // за каждое следующее место чуть дешевле — та же лесенка, что и у прежних 100 / 190 / 285 / 380.
  { id: 'ping', name: 'Ping', seats: 1, monthly: 150 },
  { id: 'echo', name: 'Echo', seats: 2, monthly: 285 },
  { id: 'pod', name: 'Pod', seats: 3, monthly: 425 },
  { id: 'fleet', name: 'Fleet', seats: 4, monthly: 570 },
]

export const PERIODS: readonly Period[] = [
  { id: '1m', months: 1, discount: 0 },
  { id: '3m', months: 3, discount: 0.1 },
  { id: '6m', months: 6, discount: 0.15 },
  { id: '12m', months: 12, discount: 0.25 },
]

/** Бесплатный Sonar — всё основное, с пределами. Скачивание треков — бесплатно и без предела (решение
 *  владельца 2026-11-18). Пределы включатся только вместе с оплатой и сервером: до них никто не ограничен. */
export const FREE_LIMITS = {
  /** Своих плейлистов Sonar. */
  playlists: 5,
  /** Перенос плейлиста из другого сервиса — треков за раз (у кого 2500 в Яндексе — перенесётся 2000). */
  import_tracks: 2000,
  /** Кэш треков на диске, МБ. */
  cache_mb: 2048,
} as const

/** Пределы и замки Deep по умолчанию выключены: без оплаты подписку не оформить, а резать своих нельзя. Включает их
 *  сервер (`PAYMENTS_ENABLED=1` → `GET /me` → `subscription.limits`), см. `Subscription.enforced`. */
export const LIMITS_ENFORCED = false

/** Чья подписка: `free` — бесплатный Sonar, `deep` — Sonar Deep (своя или место в чужой), `dev` — разработчик
 *  (всё Sonar Deep, без срока и пределов). */
export type SubscriptionTier = 'free' | 'deep' | 'dev'

export interface Subscription {
  tier: SubscriptionTier
  /** Открыты все функции Sonar Deep. */
  deep: boolean
  /** Пределы бесплатного (`FREE_LIMITS`) не действуют. */
  unlimited: boolean
  /** До какого дня, ISO-дата; `null` — без срока (или подписки нет). */
  until: string | null
  /** Тариф: своя подписка или та, где у тебя место; `null` — нет. */
  plan: PlanId | null
  /** Место в чужой подписке (`via = seat`). */
  seat: boolean
  /** Сервер включил оплату — пределы и замки Deep действуют. */
  enforced: boolean
}

/** Поле `subscription` из `GET /me` (API.md §1). */
export interface ServerSubscription {
  deep: boolean
  plan: PlanId | null
  until: number | null
  via: 'own' | 'seat' | null
  limits?: boolean
  /** Аккаунт разработчика (`users.dev` на сервере): статус «Dev» — только отсюда, не по нику. */
  dev?: boolean
  /** Время выдачи и подпись сервера (`subscription-signature.ts`). */
  iat?: number
  sig?: string
}

/** Ники разработчиков (без «@», строчными): только значок «Dev» у чужих профилей; своя подписка берёт статус с сервера (`dev`). */
export const DEV_USERNAMES: readonly string[] = ['folzy']

export const FREE_SUBSCRIPTION: Readonly<Subscription> = Object.freeze({
  tier: 'free', deep: false, unlimited: false, until: null, plan: null, seat: false, enforced: LIMITS_ENFORCED,
})
export const DEV_SUBSCRIPTION: Readonly<Subscription> = Object.freeze({
  tier: 'dev', deep: true, unlimited: true, until: null, plan: null, seat: false, enforced: LIMITS_ENFORCED,
})

/** «  @Folzy » → «folzy»: без пробелов по краям и «@» в начале, без учёта регистра. */
export const normalizeUsername = (raw: string | null | undefined): string => (raw ?? '').trim().replace(/^@+/, '').trim().toLowerCase()

const PLAN_IDS = new Set<string>(['ping', 'echo', 'pod', 'fleet'])

/** Подписка профиля — ЕДИНСТВЕННОЕ место, где это решается; все проверки Sonar Deep и пределов идут через неё.
 *  Источник — поле `subscription` из `GET /me` (живое после оплаты на сайте) вошедшего аккаунта (`id` задан): блок
 *  проверяется подписью сервера, «Dev» — его флаг `dev`, ник ничего не даёт. Чужие профили (значок «Dev» у друга;
 *  `id` нет) решаются только по нику. Пределы и замки включает сервер. */
export function subscriptionOf(
  profile: { id?: string | null; username?: string | null; subscription?: ServerSubscription | null; paidOnly?: boolean } | null | undefined,
  now: number = Date.now(),
): Readonly<Subscription> {
  const account = typeof profile?.id === 'string' && profile.id !== ''
  const server = account ? verifiedSubscription(profile.id as string, profile?.subscription) : (profile?.subscription ?? null)
  const enforced = server?.limits === true
  const nick = normalizeUsername(profile?.username)
  if ((server?.dev === true && !profile?.paidOnly) || (!account && !server && nick && DEV_USERNAMES.includes(nick))) return { ...DEV_SUBSCRIPTION, enforced }
  if (!server?.deep || expired(server, now)) return { ...FREE_SUBSCRIPTION, enforced }
  return {
    tier: 'deep',
    deep: true,
    unlimited: true,
    until: typeof server.until === 'number' ? new Date(server.until).toISOString().slice(0, 10) : null,
    plan: server.plan && PLAN_IDS.has(server.plan) ? server.plan : null,
    seat: server.via === 'seat',
    enforced,
  }
}

/** Срок с сервера прошёл, а `/me` ещё не перечитан (приложение открыто дольше срока) — Deep уже не действует. */
const expired = (server: ServerSubscription, now: number): boolean => typeof server.until === 'number' && server.until <= now

/** Перечитать `/me`, когда кончится срок Deep: не раньше чем через минуту (часы ПК могут спешить), не реже раза в сутки. */
const EXPIRY_MIN_MS = 60_000
const EXPIRY_MAX_MS = 24 * 3_600_000
export const expiryDelay = (until: number | null | undefined, now: number): number | null =>
  typeof until === 'number' ? Math.min(Math.max(until - now, EXPIRY_MIN_MS), EXPIRY_MAX_MS) : null

/** Функция Sonar Deep закрыта: оплата включена, а подписки нет. */
export const deepLocked = (sub: Readonly<Subscription>): boolean => sub.enforced && !sub.deep

/** Пространство с этого D — Sonar Deep (docs/DEEP.md: 3D · 8D · 12D · 16D); 1D и 2D — бесплатно. */
export const DEEP_SPACE_FROM = 3
/** Привязанных телефонов-пультов без Deep (docs/DEEP.md «Пульт и устройства — бесплатно 2»). */
export const FREE_REMOTE_DEVICES = 2

/** Пространство, которое правда звучит: закрытое Deep — выключено. */
export function gatedSpace(space: number, sub: Readonly<Subscription>): number {
  return deepLocked(sub) && space >= DEEP_SPACE_FROM ? 0 : space
}

/** Реверб звучит: включён и открыт. */
export function gatedReverb(on: boolean, sub: Readonly<Subscription>): boolean {
  return on && !deepLocked(sub)
}

/** Можно ли привязать ещё один телефон-пульт. */
export function canPairRemote(count: number, sub: Readonly<Subscription>): boolean {
  return !deepLocked(sub) || count < FREE_REMOTE_DEVICES
}

/** Сколько треков перенести за раз: с подпиской — все, без — до предела. */
export function importCap(total: number, sub: Readonly<Subscription>, enforced = sub.enforced): number {
  return sub.unlimited || !enforced ? total : Math.min(total, FREE_LIMITS.import_tracks)
}

/** Можно ли создать ещё один плейлист. */
export function canCreatePlaylist(count: number, sub: Readonly<Subscription>, enforced = sub.enforced): boolean {
  return sub.unlimited || !enforced || count < FREE_LIMITS.playlists
}

/** Что даёт Sonar Deep — ключи перевода, по важности; без этого музыка играет так же. Состав — docs/DEEP.md. */
export const PERKS: readonly string[] = [
  'Объёмный звук 3D · 8D · 12D · 16D',
  'Реверб и пространство: зал, клуб, собор',
  'Эквалайзер',
  'Сведение: DJ-переходы между треками и сеты без пауз',
  'Sonar Mix под себя: тонкая подстройка, свои волны, больше настроений',
  'Подробная статистика: история без срока, итоги за любой период, экспорт',
  'Больше устройств и пульт-плюс: очередь и эквалайзер ПК с iPhone, передача трека с той же секунды',
  'Перевод текстов песен',
  'Кэш треков без лимита',
  'Плейлисты без лимита',
  'Больше умных плейлистов',
  'Перенос плейлистов из сервисов без лимита',
  'Свои темы оверлея и OBS-плашки',
  'Приоритет у баг-репортов и идей в боте',
  'Чат подписчиков',
  'Доступ к бета-версиям',
]

/** Цена за весь срок, ₽: месяц — как есть, дольше — со скидкой, округлено вниз до 5 ₽. */
export function price(plan: Plan, period: Period): number {
  const raw = plan.monthly * period.months * (1 - period.discount)
  if (period.months === 1) return plan.monthly
  return Math.max(5, Math.floor(raw / 5) * 5)
}

/** Скидка в процентах от помесячной оплаты — по итоговой цене (как её увидят). */
export function savedPercent(plan: Plan, period: Period): number {
  if (period.months === 1) return 0
  return Math.round((1 - price(plan, period) / (plan.monthly * period.months)) * 100)
}

/** Ссылка на оплату на сайте; аккаунт сайт берёт по @username. */
export function payUrl(plan: PlanId, period: PeriodId, username?: string | null): string {
  const q = new URLSearchParams({ plan, period })
  if (username) q.set('u', username)
  return `${SITE_URL}/pay?${q}`
}

/** «1 799 ₽» — с тонким пробелом между тысячами. */
export const rub = (n: number): string => `${n.toLocaleString('ru-RU').replace(/\s/g, ' ')} ₽`
