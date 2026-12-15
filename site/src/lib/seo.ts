// Разметка главной для поиска: заголовок и описание на языке страницы, JSON-LD, теги подтверждения владельца.
// Чистые функции (тест рядом); `layouts/Head.astro` только вызывает их.
import { APP_CATEGORY, APP_OS, SITE_ALT_NAMES, SITE_NAME, SITE_SAME_AS, SITE_URL, VERIFY } from '../config'
import { useT, type Lang } from '../i18n'
import { jsonForScript } from './json-for-script'

/** Заголовок и описание главной: слово «плеер» на языке страницы, в es / de / pl / en — ещё и «Sonar player». */
export function homeSeo(lang: Lang): { title: string; description: string } {
  const { t } = useT(lang)
  return {
    title: t('Sonar — музыкальный плеер для Windows, iPhone и Android'),
    description: t('SoundCloud, Яндекс Музыка, YouTube Music и Spotify в одном плеере: свои лайки и плейлисты, Sonar Mix, тексты песен. Для Windows, iPhone и Android.'),
  }
}

/** `<title>`: у главной он уже начинается с «Sonar —», у остальных страниц — «<страница> — Sonar». */
export function fullTitle(title: string, home: boolean): string {
  return home ? title : `${title} — ${SITE_NAME}`
}

/** JSON-LD главной (`SoftwareApplication` и `WebSite`) строкой для `<script type="application/ld+json">`. */
export function homeJsonLd(description: string, image: string): string {
  const url = `${SITE_URL}/`
  return jsonForScript({
    '@context': 'https://schema.org',
    '@graph': [
      {
        '@type': 'SoftwareApplication',
        name: SITE_NAME,
        alternateName: [...SITE_ALT_NAMES],
        applicationCategory: APP_CATEGORY,
        operatingSystem: APP_OS,
        url,
        description,
        image,
      },
      { '@type': 'WebSite', name: SITE_NAME, url, sameAs: [...SITE_SAME_AS] },
    ],
  })
}

export interface MetaTag {
  name: string
  content: string
}

/** Теги подтверждения сайта: только на главной и только непустые. */
export function verifyTags(home: boolean, verify: Readonly<Record<'google' | 'yandex' | 'bing', string>> = VERIFY): MetaTag[] {
  if (!home) return []
  const all: MetaTag[] = [
    { name: 'google-site-verification', content: verify.google },
    { name: 'yandex-verification', content: verify.yandex },
    { name: 'msvalidate.01', content: verify.bing },
  ]
  return all.filter((m) => m.content.trim() !== '')
}
