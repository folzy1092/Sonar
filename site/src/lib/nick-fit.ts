// Подбор кегля большого ника профиля по ширине. Чистая арифметика — без DOM, чтобы её проверял тест; замеры делает
// `scripts/profile-view.ts`. Правило то же, что на ПК (`windows/src/lib/nick-fit.ts`), **менять в обоих местах**.

/** Ники до этой длины не режутся и не рвутся никогда: кегль падает сколько нужно. */
export const NICK_SHORT = 12

/** Нижняя граница масштаба. Короткий ник — почти без границы; длинный не мельче половины
 *  заданного кегля и не мельче ~14 px (ниже — перенос по словам). */
export function nickMinScale(length: number, size: number): number {
  if (length <= NICK_SHORT) return 0.25
  return Math.min(1, Math.max(0.5, 14 / size))
}

/** Масштаб кегля (0..1): `box` — ширина, которую ник может занять; `natural` — ширина ника в полный кегль
 *  (с полями под свечение). Влезает — 1. Результат не меньше `nickMinScale`. */
export function nickFitScale(box: number, natural: number, length: number, size: number): number {
  if (!(natural > 0) || !(box > 0) || natural <= box + 0.5) return 1
  // 0.98 — запас на округление ширины текста в браузере
  const s = (box / natural) * 0.98
  return Math.max(nickMinScale(length, size), Math.floor(s * 1000) / 1000)
}
