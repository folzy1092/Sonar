// Навигация хранит снимок лишь при наличии окна поиска. Остальным страницам
// не нужна инициализация поиска или сервисов для обычной кнопки «Назад».
import type { SearchSnapshot } from './search.svelte'
export const searchRoute: {
  context?: { snapshot(): SearchSnapshot; restore(s: SearchSnapshot): void }
} = {}
