// Разделы для стилей без боковой панели (COMMUNITY Э2): «Чёлка» (notch) и «Вкладки в заголовке» (titlebar).
// Подписи — ключи перевода, t() — при выводе. «Вместе» ведёт на страницу сообщества (пока — «Вместе» с чатами).
import type { NavIconName } from '../components/nav-icons'
import type { Page } from './router.svelte'

export type TopStyle = 'notch' | 'titlebar'

export interface TopItem {
  page: Page
  icon: NavIconName
  label: string
}

const ALL: TopItem[] = [
  { page: 'home', icon: 'home', label: 'Главная' },
  { page: 'player', icon: 'player', label: 'Плеер' },
  { page: 'search', icon: 'search', label: 'Поиск' },
  { page: 'library', icon: 'library', label: 'Медиатека' },
  { page: 'social', icon: 'globe', label: 'Вместе' },
]

/** «Чёлка» — все пять; в заголовке «Поиска» нет: его заменяет поле поиска-команд посередине полосы. */
export function topItems(style: TopStyle): TopItem[] {
  return style === 'titlebar' ? ALL.filter((i) => i.page !== 'search') : ALL
}

/** Стиль без боковой панели: место вкладок фиксировано, `tabs.position` не применяется. */
export const isTopStyle = (style: string): style is TopStyle => style === 'notch' || style === 'titlebar'

/** Какой пункт подсвечен на странице `page`: вложенные страницы горят своим разделом. */
export function activeTop(page: Page, items: readonly TopItem[]): Page | null {
  const owner: Partial<Record<Page, Page>> = {
    mix: 'home',
    playlist: 'library',
    artist: 'library',
    album: 'library',
    import: 'library',
    dupes: 'library',
    shared: 'library',
    friends: 'social',
    user: 'social',
  }
  const hit = items.find((i) => i.page === page)?.page ?? owner[page] ?? null
  return hit && items.some((i) => i.page === hit) ? hit : null
}
