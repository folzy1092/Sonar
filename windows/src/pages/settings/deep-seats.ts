// Кому можно отдать место в Sonar Deep: только друзьям без подписки (решение владельца 2026-12-06).
// Список таких друзей присылает сервер в `seats.candidates`; у старого сервера поля нет — тогда пусто.

/** Что написать, когда отдавать некому: у человека нет друзей, все друзья уже с Deep или мы не знаем. */
export type SeatsEmpty = 'no_friends' | 'all_deep' | 'unknown'

/** Кандидаты из ответа сервера: нет поля (старый сервер) — пустой список. */
export function candidatesOf<T>(seats: { candidates?: T[] | null } | null | undefined): T[] {
  return seats?.candidates ?? []
}

/**
 * Пустая подпись под списком кандидатов. `friendsCount` — сколько друзей у пользователя в клиенте
 * (`friends.list`), `null`, пока список не загрузился: тогда общая подпись.
 */
export function seatsEmpty(friendsCount: number | null): SeatsEmpty {
  if (friendsCount === null) return 'unknown'
  return friendsCount === 0 ? 'no_friends' : 'all_deep'
}

/** Display-only fields from the authenticated subscription endpoint. Legacy end is total coverage. */
export interface SubscriptionSchedule {
  deep: boolean
  plan?: string | null
  via?: string | null
  ends_at?: number | null
  plan_ends_at?: number | null
  subscription_ends_at?: number | null
  next_plan?: string | null
  next_plan_starts_at?: number | null
}

type Timeline = {
  planEnd: number | null
  totalEnd: number | null
  nextPlan: 'ping' | 'echo' | 'pod' | 'fleet' | null
  nextStart: number | null
}

export function subscriptionTimeline(state: SubscriptionSchedule | null | undefined): Timeline {
  const valid = (value: unknown): number | null => typeof value === 'number' && Number.isSafeInteger(value)
    && value > 0 && value <= 253402300799999 ? value : null
  if (!state?.deep) return { planEnd: null, totalEnd: null, nextPlan: null, nextStart: null }
  const legacy = valid(state.ends_at)
  const proposed = valid(state.subscription_ends_at)
  const totalEnd = proposed !== null && (legacy === null || proposed <= legacy) ? proposed : legacy
  const candidate = valid(state.plan_ends_at)
  const planEnd = candidate !== null && (totalEnd === null || candidate <= totalEnd) ? candidate : null
  if (state.via === 'seat') return { planEnd, totalEnd: planEnd, nextPlan: null, nextStart: null }
  const next = state.next_plan
  const nextPlan = next === 'ping' || next === 'echo' || next === 'pod' || next === 'fleet' ? next : null
  if (state.via === 'own' && nextPlan && nextPlan !== state.plan && planEnd !== null && totalEnd !== null
      && totalEnd > planEnd && valid(state.next_plan_starts_at) === planEnd) {
    return { planEnd, totalEnd, nextPlan, nextStart: planEnd }
  }
  return { planEnd, totalEnd, nextPlan: null, nextStart: null }
}
