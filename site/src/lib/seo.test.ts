import { describe, expect, test } from 'vitest'
import { SITE_URL } from '../config'
import { LANGS, href, type Lang } from '../i18n'
import { ogImagePath } from './og'
import { fullTitle, homeJsonLd, homeSeo, verifyTags } from './seo'
import { sitemapXml } from './sitemap'

/** Слово «плеер» на языке страницы (регистр не важен). */
const WORD: Record<Lang, string> = { ru: 'плеер', uk: 'плеєр', en: 'player', de: 'player', pl: 'odtwarzacz', es: 'reproductor' }
const count = (text: string, word: string) => text.toLowerCase().split(word).length - 1

describe.each(LANGS)('главная, язык %s', (lang) => {
  const { title, description } = homeSeo(lang)

  test('title: слово «плеер» по разу, 30–60 знаков', () => {
    expect(count(title, WORD[lang])).toBe(1)
    expect(title.length).toBeGreaterThanOrEqual(30)
    expect(title.length).toBeLessThanOrEqual(60)
    expect(title.startsWith('Sonar')).toBe(true)
  })

  test('description: слово «плеер» ровно один раз (в en / de это и есть «Sonar player»), 100–160 знаков', () => {
    expect(count(description, WORD[lang])).toBe(1)
    expect(description.length).toBeGreaterThanOrEqual(100)
    expect(description.length).toBeLessThanOrEqual(160)
  })

  test('en / de / pl / es: в description латинское «Sonar player»', () => {
    if (['en', 'de', 'pl', 'es'].includes(lang)) expect(description).toContain('Sonar player')
  })

  test('<title> главной — без голого «Sonar» и без дубля «— Sonar»', () => {
    const full = fullTitle(title, true)
    expect(full).toBe(title)
    expect(full).not.toBe('Sonar')
    expect(full.endsWith('— Sonar')).toBe(false)
  })

  test('JSON-LD парсится и содержит alternateName', () => {
    const image = new URL(ogImagePath(lang, '/'), SITE_URL).href
    const ld = JSON.parse(homeJsonLd(description, image))
    const app = ld['@graph'].find((n: { '@type': string }) => n['@type'] === 'SoftwareApplication')
    const site = ld['@graph'].find((n: { '@type': string }) => n['@type'] === 'WebSite')
    expect(app.alternateName).toEqual(['Sonar player', 'Sonar плеер', 'Sonar плеєр', 'Sonar music player'])
    expect(app).toMatchObject({
      name: 'Sonar',
      applicationCategory: 'MultimediaApplication',
      operatingSystem: 'Windows, iOS, Android',
      url: 'https://try-sonar.ru/',
      description,
      image,
    })
    expect(site).toMatchObject({ name: 'Sonar', url: 'https://try-sonar.ru/', sameAs: ['https://t.me/SonarUpdates', 'https://t.me/SonarMusicApp'] })
    expect(JSON.stringify(ld)).not.toMatch(/aggregateRating|offers|review/)
  })
})

describe('остальные страницы', () => {
  test('заголовок «<страница> — Sonar» не меняется', () => {
    expect(fullTitle('Скачать', false)).toBe('Скачать — Sonar')
  })
})

describe('JSON-LD в <script>', () => {
  test('«<» не может закрыть тег', () => {
    const raw = homeJsonLd('</script><b>', '/x.png')
    expect(raw).not.toContain('<')
    expect(JSON.parse(raw)['@graph'][0].description).toBe('</script><b>')
  })
})

describe('теги подтверждения', () => {
  const empty = { google: '', yandex: '', bing: '' }

  test('пустой VERIFY не рисует тегов', () => {
    expect(verifyTags(true, empty)).toEqual([])
    expect(verifyTags(true, { google: '  ', yandex: '', bing: '' })).toEqual([])
    expect(verifyTags(true)).toEqual([]) // настоящий VERIFY из config.ts
  })

  test('рисует только непустые и только на главной', () => {
    const v = { google: 'g1', yandex: '', bing: 'b1' }
    expect(verifyTags(true, v)).toEqual([
      { name: 'google-site-verification', content: 'g1' },
      { name: 'msvalidate.01', content: 'b1' },
    ])
    expect(verifyTags(false, v)).toEqual([])
  })
})

describe('sitemap главной', () => {
  test('включает главную на всех языках', () => {
    const xml = sitemapXml(SITE_URL)
    for (const l of LANGS) expect(xml).toContain(`<loc>${SITE_URL}${href(l, '/')}</loc>`)
  })
})
