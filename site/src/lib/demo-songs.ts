// Экранные данные. Единственный воспроизводимый файл подключает TransitionDemo.
export const songs = {
  coinflip: { cv: 2, title: 'coinflip', album: 'coinflip', artist: 'cowboyclicker', time: '1:11', service: 'sc' },
  dark: { cv: 12, title: 'Проснулся В Темноте', album: 'Одиночная Психическая Атака', artist: 'GONE.Fludd', time: '2:43', service: 'ym' },
  know: { cv: 17, title: 'I KNOW ?', album: 'UTOPIA', artist: 'Travis Scott', time: '3:31', service: 'yt' },
  mumble: { cv: 11, title: 'МАМБЛ', album: "BOYS DON'T CRY", artist: 'GONE.Fludd', time: '2:36', service: 'ym' },
  sky: { cv: 33, title: 'Sky', album: 'Whole Lotta Red', artist: 'Playboi Carti', time: '3:13', service: 'yt' },
  superhero: { cv: 36, title: 'Superhero (Heroes & Villains)', album: 'HEROES & VILLAINS', artist: 'Metro Boomin, Future & Chris Brown', time: '3:03', service: 'sp' },
  stars: { cv: 4, title: '7 stars', album: 'wonderland33', artist: 'ONDA ANDAR', time: '2:57', service: 'yt' },
} as const

// Пример входных строк без найденной обложки и ссылки на сервис.
export const unmatched = [
  { title: 'Million', artist: 'Big Baby Tape, kizaru', time: '2:14' },
  { title: 'На бумере', artist: 'Aarne, Платина', time: '2:33' },
  { title: 'вредно', artist: 'madk1d', time: '1:37' },
] as const

export const coverUrl = (n: number): string => `/shots/cv-${n}.jpg`
