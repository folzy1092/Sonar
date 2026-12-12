// Вёрстка мини-окна (app/MiniWindow.svelte), которое владелец тянет мышью (mini.rs: 340×64 … 900×300).
// Содержимое растёт пропорционально, пока хватает и ширины, и высоты, — без перекосов; лишняя высота
// достаётся обложке и названию, лишняя ширина — тексту.

/** Стандартный размер мини-окна, логические пиксели — как `W` и `H` в mini.rs. */
export const MINI_W = 340
export const MINI_H = 64

/** Во сколько раз увеличить содержимое при окне `w`×`h`: по меньшей из сторон, меньше стандартного не бывает. */
export function miniScale(w: number, h: number): number {
  if (!Number.isFinite(w) || !Number.isFinite(h)) return 1
  return Math.max(1, Math.min(w / MINI_W, h / MINI_H))
}

/** Хватает ли высоты (после увеличения) на название в две строки. */
export function miniTall(h: number, k: number): boolean {
  return h / k >= 90
}
