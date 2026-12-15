// Адреса сайта. Сайт и API отдаёт один сервер на Velt (SERVER_PROMPT этап 6), поэтому API — свой путь `/api`.
// `null` вернёт честные заготовки статуса и профиля (сайт без сервера, например `npm run dev`).
export const SITE_URL = 'https://try-sonar.ru'
export const API_URL: string | null = '/api'

export const LINKS = {
  // выпущенная в админке сборка; пока её нет, сервер отвечает 302 на сборку CI (api/updates.py)
  windowsExe: `${SITE_URL}/downloads/release/Sonar-setup.exe`,
  iosIpa: `${SITE_URL}/downloads/release/Sonar.ipa`,
  androidApk: `${SITE_URL}/downloads/release/Sonar.apk`,
  channel: 'https://t.me/SonarUpdates',
  bot: 'https://t.me/SonarMusicApp',
  /** «Баг / Идея» в боте открывается кнопкой; deep link ведёт прямо к ней. */
  botReport: 'https://t.me/SonarMusicApp?start=report',
  botSupport: 'https://t.me/SonarMusicApp?start=support',
} as const

/** Постоянные строки для разметки поисковиков (JSON-LD главной, `lib/seo.ts`). */
export const SITE_NAME = 'Sonar'
export const SITE_ALT_NAMES = ['Sonar player', 'Sonar плеер', 'Sonar плеєр', 'Sonar music player'] as const
export const APP_CATEGORY = 'MultimediaApplication'
export const APP_OS = 'Windows, iOS, Android'
export const SITE_SAME_AS = [LINKS.channel, LINKS.bot] as const

/** Подтверждение владельца сайта в Google, Яндексе и Bing. Значение вписывает владелец; пустое — тег не выводится.
 *  Яндекс уже подтверждён файлом `public/yandex_aa8269024316c628.html`, google — `public/google6d691e5e2a659d22.html`. */
export const VERIFY = { google: '', yandex: '', bing: '' }
