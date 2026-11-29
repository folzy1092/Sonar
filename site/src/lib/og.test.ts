import { readdirSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { DICTS } from '../i18n'
import { OG_PAGES, cardSvg, ogImagePath, wrap } from './og'

describe('превью страниц', () => {
  it('у каждой страницы сайта — своя карточка', () => {
    const pages = readdirSync(new URL('../pages/[...lang]/', import.meta.url))
      .filter((f) => f.endsWith('.astro') && f !== '404.astro')
      .map((f) => (f === 'index.astro' ? '/' : `/${f.replace('.astro', '')}`))
    for (const p of pages) expect(OG_PAGES[p], p).toBeDefined()
    expect(ogImagePath('en', '/faq/')).toBe('/og/en/faq.png')
    expect(ogImagePath('ru', '/нет-такой')).toBe('/og/ru/home.png')
  })

  it('заголовки карточек переведены', () => {
    for (const { title } of Object.values(OG_PAGES)) for (const [lang, d] of Object.entries(DICTS)) expect(d[title], `${lang}: ${title}`).toBeTruthy()
  })

  it('перенос по словам и многоточие', () => {
    expect(wrap('Частые вопросы', 22, 3)).toEqual(['Частые вопросы'])
    const long = wrap('слово '.repeat(40), 22, 3)
    expect(long).toHaveLength(3)
    expect(long[2].endsWith('…')).toBe(true)
  })

  it('текст в SVG экранирован', () => {
    const svg = cardSvg('<b>"A" & B</b>', 'data:image/png;base64,AA')
    expect(svg).toContain('&lt;b&gt;&quot;A&quot; &amp; B&lt;/b&gt;')
    expect(svg).not.toContain('<b>')
  })
})
