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
