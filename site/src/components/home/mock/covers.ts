// Обложки макета ПК. `cv-1…10` — треки владельца (макеты iPhone), `cv-11…39` — известные релизы разных жанров,
// чтобы мозаики не повторялись. Файлы — `public/shots/cv-N.jpg` (240 px). Подмена обложки — заменить файл, номер не менять.
export const COVER_ARTIST: Readonly<Record<number, string>> = {
  11: 'GONE.Fludd',
  12: 'GONE.Fludd',
  13: 'The Weeknd',
  14: 'Dua Lipa',
  15: 'Billie Eilish',
  16: 'Kendrick Lamar',
  17: 'Travis Scott',
  18: 'Tame Impala',
  19: 'Radiohead',
  20: 'Daft Punk',
  21: 'Frank Ocean',
  22: 'Tyler, The Creator',
  23: 'Arctic Monkeys',
  24: 'Lana Del Rey',
  25: 'Mac Miller',
  26: 'Post Malone',
  27: 'Olivia Rodrigo',
  28: 'Bad Bunny',
  29: 'Charli xcx',
  30: 'SZA',
  31: 'Gorillaz',
  32: 'Fred again..',
  33: 'Playboi Carti',
  34: 'Joji',
  35: 'The Neighbourhood',
  36: 'Metro Boomin',
  37: 'Sabrina Carpenter',
  38: 'Kanye West',
  39: 'Pink Floyd',
}

export const coverUrl = (n: number): string => `/shots/cv-${n}.jpg`

/** Уникальные исполнители обложек, в порядке появления: подпись «кто в подборке». */
export function artistsOf(cells: readonly number[]): string[] {
  return [...new Set(cells.map((n) => COVER_ARTIST[n]).filter((a): a is string => !!a))]
}

/** Аватар исполнителя: `public/shots/av/<имя>.jpg` (96 px) — фото из открытых карточек артистов, у cowboyclicker с SoundCloud. */
export const avatarUrl = (artist: string): string =>
  `/shots/av/${artist.toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '')}.jpg`
