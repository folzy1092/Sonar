import { describe, expect, it } from 'vitest'
import { buildNumber, dateLabel, isSafeUrl, optionLabel, parseSiteBuilds, pickNotes, sizeLabel, type SiteBuild } from './builds-live'

const build = (over: Partial<SiteBuild> = {}): SiteBuild => ({
  tag: 'windows-v0.3.2',
  version: '0.3.2',
  publishedAt: Date.UTC(2026, 11, 5, 12),
  size: 18_700_000,
  notes: { ru: 'Привет', en: 'Hello' },
  url: 'https://try-sonar.ru/downloads/release/windows-v0.3.2/Sonar-setup.exe',
  current: false,
  ...over,
})

describe('подпись пункта выбора', () => {
  it('текущая — слово вместо даты', () => {
    expect(optionLabel(build({ version: '0.4.0', current: true }), 'en', 'current', 'UTC')).toBe('0.4.0 · current')
  })

  it('старая — версия и дата по языку страницы', () => {
    expect(optionLabel(build(), 'en', 'current', 'UTC')).toBe('0.3.2 · Dec 5, 2026')
    expect(optionLabel(build(), 'de', 'aktuell', 'UTC')).toBe('0.3.2 · 5. Dez. 2026')
  })

  it('даты нет — только версия', () => {
    expect(optionLabel(build({ publishedAt: 0 }), 'en', 'current', 'UTC')).toBe('0.3.2')
    expect(dateLabel(0, 'en')).toBe('')
  })

  it('кривой язык не роняет подпись', () => {
    expect(optionLabel(build(), 'не-язык!', 'current', 'UTC')).toBe('0.3.2')
  })
})

describe('«Что нового»', () => {
  it('язык страницы, иначе английский, иначе русский', () => {
    const notes = { ru: 'ру', en: 'en', uk: 'укр' }
    expect(pickNotes(notes, 'uk')).toBe('укр')
    expect(pickNotes(notes, 'de')).toBe('en')
    expect(pickNotes({ ru: 'ру' }, 'de')).toBe('ру')
    expect(pickNotes({}, 'en')).toBe('')
  })

  it('ru на русской странице', () => {
    expect(pickNotes({ ru: 'ру', en: 'en' }, 'ru')).toBe('ру')
  })
})

describe('размер', () => {
  it('мегабайты с одной цифрой и единица из переводов', () => {
    expect(sizeLabel(18_874_368, 'MB')).toBe('18.0 MB')
    expect(sizeLabel(9_000_000, 'МБ')).toBe('8.6 МБ')
  })

  it('размер неизвестен — пусто', () => {
    expect(sizeLabel(0, 'MB')).toBe('')
    expect(sizeLabel(-5, 'MB')).toBe('')
  })
})

describe('номер сборки iPhone', () => {
  it('берётся из конца тега', () => {
    expect(buildNumber('ios-build-751')).toBe('751')
    expect(buildNumber('ios-build')).toBe('')
    expect(buildNumber('')).toBe('')
  })
})

describe('разбор ответа сервера', () => {
  it('читает обе платформы в порядке сервера', () => {
    const json = {
      windows: [
        { tag: 'windows-v0.4.0', version: '0.4.0', published_at: 1765000000000, size: 100, notes: { ru: 'а', en: 'b' }, url: '/downloads/release/x.exe', current: true },
        { tag: 'windows-v0.3.2', version: '0.3.2', published_at: 1764000000000, size: 90, notes: { ru: 'а' }, url: 'https://try-sonar.ru/x.exe', current: false },
      ],
      ios: [],
    }
    const out = parseSiteBuilds(json)
    expect(out?.windows.map((b) => b.version)).toEqual(['0.4.0', '0.3.2'])
    expect(out?.windows[0].current).toBe(true)
    expect(out?.ios).toEqual([])
  })

  it('мусор вместо ответа — null, мусор в записях — пропуск', () => {
    expect(parseSiteBuilds(null)).toBeNull()
    expect(parseSiteBuilds('x')).toBeNull()
    const out = parseSiteBuilds({
      windows: [null, 5, { version: '', url: '/a' }, { version: '1.0.0', url: 'javascript:alert(1)' }, { version: '1.0.1', url: '/ok' }],
    })
    expect(out?.windows.map((b) => b.version)).toEqual(['1.0.1'])
    expect(out?.ios).toEqual([])
  })

  it('чужие ключи в notes и пустые тексты отбрасываются', () => {
    const out = parseSiteBuilds({ windows: [{ version: '1.0.0', url: '/a', notes: { ru: ' текст ', en: '  ', '__proto__x': 'z', 'ru-RU': 'q' } }] })
    expect(out?.windows[0].notes).toEqual({ ru: 'текст' })
  })
})

describe('адрес в кнопке', () => {
  it('свой путь и https — можно, остальное — нет', () => {
    expect(isSafeUrl('/downloads/release/Sonar.ipa')).toBe(true)
    expect(isSafeUrl('https://try-sonar.ru/a.exe')).toBe(true)
    expect(isSafeUrl('//evil.example/a.exe')).toBe(false)
    expect(isSafeUrl('http://try-sonar.ru/a.exe')).toBe(false)
    expect(isSafeUrl('javascript:alert(1)')).toBe(false)
  })
})
