// WEB-04. Сравниваем приложения сервисов. Подключение в Sonar проверяется отдельно.
// Номер ссылки выбирается только в пределах соответствующего сервиса.
export const CHECKED = '2026-12-27'
export const PROVIDERS = ['sc','ym','yt','sp','am','dz'] as const
export const COMPARE_COLUMNS = ['sonar', ...PROVIDERS] as const
export type Provider = typeof PROVIDERS[number]
export type CompareColumn = typeof COMPARE_COLUMNS[number]
export const STATES = {
  yes: 'Есть', partial: 'Частично', paid: 'По подписке', device: 'Зависит от устройства', unknown: 'Не подтверждено',
} as const
export interface Cell {
  status: keyof typeof STATES
  source?: string
  note?: string
}
export interface CompareRow {
  text: string
  detail: string
  cells: Record<CompareColumn, Cell>
}

const sources = {
  "sc": [
    "https://help.soundcloud.com/hc/en-us/articles/360052599653-Get-Started-with-SoundCloud-Go",
    "https://help.soundcloud.com/hc/en-us/articles/360051838074-High-Quality-Streaming",
    "https://help.soundcloud.com/hc/en-us/articles/360051736074-SoundCloud-Go-Go-DJ-availability",
    "https://help.soundcloud.com/hc/en-us/articles/35649172918811-Move-Your-Music-to-SoundCloud",
    "https://help.soundcloud.com/hc/en-us/articles/115000099353-Daily-Drops-playlist"
  ],
  "ym": [
    "https://www.yandex.ru/support/music/ru/listening-and-settings/player-functions",
    "https://yandex.ru/support/music/ru/collection/sync-and-transfer",
    "https://yandex.ru/company/news/03-21-08-2024",
    "https://yandex.ru/support/music/ru/registration-and-login",
    "https://alice.yandex.ru/support/ru/station/music-streaming.html",
    "https://www.yandex.ru/support/plus-other/ru/"
  ],
  "yt": [
    "https://support.google.com/youtubemusic/answer/9076559?hl=en",
    "https://support.google.com/youtubemusic/answer/14729358?hl=en",
    "https://support.google.com/youtubemusic/answer/9266556?hl=en",
    "https://support.google.com/youtubemusic/answer/6313542",
    "https://support.google.com/youtubemusic/answer/9231765?co=GENIE.Platform%3DAndroid&hl=en",
    "https://support.google.com/youtubemusic/answer/6313540?hl=en",
    "https://support.google.com/youtubemusic/thread/246044029/youtube-music-new-features-highlights-nov-2023?hl=en",
    "https://support.google.com/youtubemusic/answer/6313529?hl=en"
  ],
  "sp": [
    "https://support.spotify.com/us/article/audio-quality/",
    "https://support.spotify.com/us/article/your-premium-benefits/",
    "https://support.spotify.com/us/article/importing-your-playlists-to-spotify/",
    "https://support.spotify.com/uk/article/lyrics/",
    "https://support.spotify.com/us/article/spotify-connect/",
    "https://support.spotify.com/bb/article/jam/",
    "https://support.spotify.com/uk/article/find-playlists/",
    "https://support.spotify.com/us/article/where-spotify-is-available/"
  ],
  "am": [
    "https://support.apple.com/en-euro/guide/iphone/iph103c19002/27/ios/27",
    "https://support.apple.com/guide/iphone/sing-along-with-apple-music-iphe16e0f316/27/ios/27",
    "https://support.apple.com/en-us/108767",
    "https://support.apple.com/en-bh/118285",
    "https://support.apple.com/en-us/118295",
    "https://support.apple.com/en-euro/guide/music/musa79bdeff/1.7/mac/27",
    "https://support.apple.com/en-mide/118205",
    "https://support.apple.com/en-euro/guide/iphone/iphcfadf0701/27/ios/27"
  ],
  "dz": [
    "https://newsroom-deezer.com/2026/10/deezer-hifi-24-bit-192-khz/",
    "https://newsroom-deezer.com/2026/02/deezer-launches-flow-tuner-personalized-recommendations/",
    "https://newsroom-deezer.com/2022/04/deezer-first-to-launch-in-app-lyrics-translation/",
    "https://newsroom-deezer.com/2021/10/build-your-deezer-library-without-losing-any-favorites/"
  ]
} as const

function cited(id: Provider, status: Exclude<Cell['status'],'unknown'>, link: number, note?: string): Cell {
  return { status, source:sources[id][link], note }
}
const unknown: Cell = { status:'unknown' }

export const COMPARE_ROWS: readonly CompareRow[] = [
  {
    text: 'Один плейлист и одна очередь из разных сервисов',
    detail: 'SoundCloud → Яндекс Музыка',
    cells: {
      sonar: {status:'yes'},
      sc: unknown,
      ym: unknown,
      yt: unknown,
      sp: unknown,
      am: unknown,
      dz: unknown,
    },
  },
  {
    text: 'Перенос плейлистов',
    detail: 'Проверь совпадения по ссылке перед импортом.',
    cells: {
      sonar: {status:'yes'},
      sc: cited('sc', 'device', 3, 'Move Your Music'),
      ym: cited('ym', 'yes', 1),
      yt: cited('yt', 'yes', 1),
      sp: cited('sp', 'yes', 2, 'Tune My Music'),
      am: cited('am', 'paid', 0, 'iOS 18.4+'),
      dz: cited('dz', 'yes', 3, 'Tune My Music'),
    },
  },
  {
    text: 'Прослушивание трека целиком',
    detail: 'Трек может быть в каталоге, но доступен только отрывок. Проверь доступ в приложении сервиса.',
    cells: {
      sonar: {status:'partial'},
      sc: cited('sc', 'partial', 0, 'Free · Go+'),
      ym: cited('ym', 'paid', 3, 'Yandex Plus'),
      yt: cited('yt', 'partial', 7, 'Free · Premium'),
      sp: cited('sp', 'partial', 1, 'Premium'),
      am: cited('am', 'paid', 7, 'Apple Music · iPhone'),
      dz: cited('dz', 'partial', 0, 'HiFi'),
    },
  },
  {
    text: 'Персональные рекомендации',
    detail: 'Sonar Mix',
    cells: {
      sonar: {status:'yes'},
      sc: cited('sc', 'yes', 4, 'Daily Drops'),
      ym: cited('ym', 'yes', 3),
      yt: cited('yt', 'yes', 3),
      sp: cited('sp', 'yes', 6),
      am: cited('am', 'paid', 5, 'macOS'),
      dz: cited('dz', 'yes', 1, 'Flow'),
    },
  },
  {
    text: 'Текст песни в плеере',
    detail: 'Подсветка зависит от разметки конкретной песни.',
    cells: {
      sonar: {status:'partial'},
      sc: unknown,
      ym: cited('ym', 'partial', 0),
      yt: cited('yt', 'device', 6, 'Premium · TV'),
      sp: cited('sp', 'partial', 3),
      am: cited('am', 'paid', 1, 'Sing · iPhone'),
      dz: cited('dz', 'partial', 2),
    },
  },
  {
    text: 'Качество и обработка звука',
    detail: 'Скорость и эквалайзер бесплатны. Для сведения треков нужен Sonar Deep.',
    cells: {
      sonar: {status:'yes'},
      sc: cited('sc', 'paid', 1, 'Go+ · HQ'),
      ym: cited('ym', 'paid', 2, 'Yandex Plus · Lossless'),
      yt: cited('yt', 'paid', 0, 'Premium · Android'),
      sp: cited('sp', 'yes', 0, 'Free · Premium'),
      am: cited('am', 'paid', 4, 'Lossless'),
      dz: cited('dz', 'paid', 0, 'HiFi'),
    },
  },
  {
    text: 'Совместное прослушивание',
    detail: 'В комнате у каждого должен быть доступ к треку.',
    cells: {
      sonar: {status:'partial'},
      sc: unknown,
      ym: unknown,
      yt: unknown,
      sp: cited('sp', 'partial', 5, 'Jam · Premium'),
      am: cited('am', 'partial', 2, 'SharePlay'),
      dz: unknown,
    },
  },
  {
    text: 'Управление с другого устройства',
    detail: 'iPhone → Windows · Wi-Fi',
    cells: {
      sonar: {status:'device'},
      sc: unknown,
      ym: cited('ym', 'device', 4, 'Yandex Station'),
      yt: cited('yt', 'device', 4, 'Cast · Wi-Fi'),
      sp: cited('sp', 'device', 4, 'Spotify Connect'),
      am: cited('am', 'device', 2, 'SharePlay'),
      dz: unknown,
    },
  },
  {
    text: 'Поиск сразу по всем сервисам',
    detail: 'SoundCloud · Яндекс Музыка · YouTube Music · Spotify',
    cells: {
      sonar: {status:'yes'},
      sc: unknown,
      ym: unknown,
      yt: unknown,
      sp: unknown,
      am: unknown,
      dz: unknown,
    },
  },
  {
    text: 'Запасная версия трека',
    detail: 'Если исходный трек недоступен, Sonar ищет совпадение в другом сервисе.',
    cells: {
      sonar: {status:'partial'},
      sc: unknown,
      ym: unknown,
      yt: unknown,
      sp: unknown,
      am: unknown,
      dz: unknown,
    },
  },
  {
    text: 'Скорость воспроизведения для музыки',
    detail: 'Windows · iPhone · Android',
    cells: {
      sonar: {status:'yes'},
      sc: unknown,
      ym: unknown,
      yt: unknown,
      sp: unknown,
      am: unknown,
      dz: unknown,
    },
  },
  {
    text: 'Синхронизация медиатеки',
    detail: 'Windows · iPhone · Android',
    cells: {
      sonar: {status:'yes'},
      sc: unknown,
      ym: cited('ym', 'yes', 1),
      yt: unknown,
      sp: unknown,
      am: cited('am', 'paid', 3, 'Sync Library'),
      dz: unknown,
    },
  },
  {
    text: 'Доступность по регионам',
    detail: 'Полный трек зависит от сервиса, региона и подписки.',
    cells: {
      sonar: {status:'partial'},
      sc: cited('sc', 'partial', 2, 'Go+'),
      ym: cited('ym', 'partial', 3, 'Yandex Plus'),
      yt: cited('yt', 'partial', 5),
      sp: cited('sp', 'partial', 7),
      am: cited('am', 'partial', 6),
      dz: cited('dz', 'partial', 0, 'HiFi'),
    },
  },
]
