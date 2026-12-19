// Превью страниц в Telegram и Discord (docs/PACK_1.md §4.4): своя карточка с названием страницы, а не скрин
// приложения. Картинки собираются при сборке сайта (`pages/og/[lang]/[slug].png.ts`, SVG → PNG через sharp),
// здесь — какая страница какую карточку берёт и сама разметка карточки (чистые функции, тест рядом).

/** Страница (путь без языка) → имя карточки и заголовок (ключ перевода). */
export const OG_PAGES: Readonly<Record<string, { slug: string; title: string }>> = {
  '/': { slug: 'home', title: 'Свой плеер для SoundCloud, Яндекс Музыки, YouTube Music и Spotify.' },
  '/download': { slug: 'download', title: 'Скачать' },
  '/settings-share': { slug: 'settings-share', title: 'Профиль настроек' },
  '/faq': { slug: 'faq', title: 'Частые вопросы' },
  '/api': { slug: 'api', title: 'API — «сейчас играет»' },
  '/pay': { slug: 'pay', title: 'Оформить Sonar Deep' },
  '/status': { slug: 'status', title: 'Статус сервисов' },
  '/licenses': { slug: 'licenses', title: 'Лицензии' },
  '/privacy': { slug: 'privacy', title: 'Конфиденциальность' },
  '/terms': { slug: 'terms', title: 'Условия использования' },
  '/subscription': { slug: 'subscription', title: 'Условия подписки' },
  '/delete': { slug: 'delete', title: 'Удаление данных' },
  '/t': { slug: 'track', title: 'Трек в Sonar' },
  '/p': { slug: 'playlist', title: 'Плейлист в Sonar' },
  '/account': { slug: 'account', title: 'Кабинет Sonar' },
}

export const OG_W = 1200
export const OG_H = 630

/** Карточка страницы: путь без языка → `/og/<язык>/<имя>.png`; незнакомая страница — главная. */
export function ogImagePath(lang: string, path: string): string {
  const clean = path.replace(/\/+$/, '') || '/'
  return `/og/${lang}/${(OG_PAGES[clean] ?? OG_PAGES['/']).slug}.png`
}

const escapeXml = (s: string) =>
  s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;')

/** Перенос по словам в `max` строк по ~`width` знаков; не влезло — многоточие в конце последней. */
export function wrap(text: string, width: number, max: number): string[] {
  const words = text.replace(/\s+/g, ' ').trim().split(' ')
  const lines: string[] = []
  let cur = ''
  for (const w of words) {
    const next = cur ? `${cur} ${w}` : w
    if (next.length <= width || !cur) cur = next
    else {
      lines.push(cur)
      cur = w
    }
  }
  if (cur) lines.push(cur)
  if (lines.length <= max) return lines
  const kept = lines.slice(0, max)
  kept[max - 1] = `${kept[max - 1].replace(/[\s,.;:—-]+$/, '')}…`
  return kept
}

/** SVG карточки 1200×630: знак Sonar, заголовок крупно, адрес сайта. `icon` — data:-адрес PNG знака. */
export function cardSvg(title: string, icon: string, site = 'try-sonar.ru'): string {
  const size = title.length <= 20 ? 84 : 58
  // DejaVu Sans Bold ≈ 0,64 кегля на знак; поле текста — 1040 px
  const lines = wrap(title, Math.floor(1040 / (size * 0.64)), 3)
  const top = OG_H - 150 - (lines.length - 1) * size * 1.12
  const text = lines
    .map((l, i) => `<tspan x="80" y="${Math.round(top + i * size * 1.12)}">${escapeXml(l)}</tspan>`)
    .join('')
  return `<svg xmlns="http://www.w3.org/2000/svg" width="${OG_W}" height="${OG_H}" viewBox="0 0 ${OG_W} ${OG_H}">
<defs><clipPath id="r"><rect x="80" y="72" width="88" height="88" rx="22"/></clipPath><radialGradient id="g" cx="0.15" cy="0.1" r="0.9"><stop offset="0" stop-color="#202027"/><stop offset="1" stop-color="#050506"/></radialGradient></defs>
<rect width="100%" height="100%" fill="url(#g)"/>
<image href="${icon}" x="80" y="72" width="88" height="88" clip-path="url(#r)"/>
<text x="188" y="132" font-family="DejaVu Sans, Arial, sans-serif" font-size="44" font-weight="700" fill="#f4f4f5">Sonar</text>
<text font-family="DejaVu Sans, Arial, sans-serif" font-size="${size}" font-weight="700" fill="#f4f4f5" letter-spacing="-1">${text}</text>
<text x="80" y="${OG_H - 72}" font-family="DejaVu Sans, Arial, sans-serif" font-size="30" fill="#8b8b94">${escapeXml(site)}</text>
</svg>`
}
