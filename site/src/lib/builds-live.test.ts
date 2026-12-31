import { describe, expect, it } from 'vitest'
import {
  buildNumber,
  dateLabel,
  isSafeUrl,
  optionLabel,
  parseSiteBuilds,
  readChannel,
  readChannels,
  releaseOnly,
  sizeLabel,
  type SiteBuild,
  type SiteBuilds,
} from './builds-live'

const build = (over: Partial<SiteBuild> = {}): SiteBuild => ({
  tag: 'windows-v0.3.2',
  version: '0.3.2',
  build: null,
  publishedAt: Date.UTC(2026, 11, 5, 12),
  size: 18_700_000,
  url: 'https://try-sonar.ru/downloads/release/windows-v0.3.2/Sonar-setup.exe',
  current: false,
  channel: 'release',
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
        { tag: 'windows-v0.4.0', version: '0.4.0', published_at: 1765000000000, size: 100, url: '/downloads/release/x.exe', current: true },
        { tag: 'windows-v0.3.2', version: '0.3.2', published_at: 1764000000000, size: 90, url: 'https://try-sonar.ru/x.exe', current: false },
      ],
      ios: [],
    }
    const out = parseSiteBuilds(json)
    expect(out?.windows.map((b) => b.version)).toEqual(['0.4.0', '0.3.2'])
    expect(out?.windows[0].current).toBe(true)
    expect(out?.ios).toEqual([])
  })

  it('+N в версии уходит в build, версия остаётся без неё', () => {
    const out = parseSiteBuilds({ windows: [{ tag: 'windows-v0.5.0', version: '0.5.0+12', url: '/a' }, { tag: 'windows-v0.4.355', version: '0.4.355', url: '/b' }] })
    expect(out?.windows.map((b) => [b.version, b.build])).toEqual([['0.5.0', 12], ['0.4.355', null]])
  })

  it('iPhone: номер сборки из тега, у Windows число в теге сборкой не считается', () => {
    const out = parseSiteBuilds({ ios: [{ tag: 'ios-build-751', version: '0.5.0', url: '/i' }], windows: [{ tag: 'windows-v0.1.23', version: '0.1.23', url: '/w' }] })
    expect(out?.ios[0].build).toBe(751)
    expect(out?.windows[0].build).toBeNull()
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

  it('android: нет в ответе — пустой список, есть — разбирается как остальные', () => {
    expect(parseSiteBuilds({ windows: [], ios: [] })?.android).toEqual([])
    const out = parseSiteBuilds({
      android: [{ tag: 'android-v0.1.0', version: '0.1.0', url: '/downloads/release/android-v0.1.0/Sonar.apk', current: true }, { version: '0.0.9', url: 'javascript:x' }],
    })
    expect(out?.android.map((b) => b.version)).toEqual(['0.1.0'])
    expect(out?.android[0].current).toBe(true)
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

describe('канал сборки', () => {
  it('channel у записи читается; нет или незнакомый — release', () => {
    const out = parseSiteBuilds({
      windows: [
        { version: '0.6.0', url: '/a', channel: 'dev', current: true },
        { version: '0.5.1', url: '/b', channel: 'beta' },
        { version: '0.5.0', url: '/c', channel: 'release' },
        { version: '0.4.0', url: '/d' },
        { version: '0.3.0', url: '/e', channel: 'nightly' },
        { version: '0.2.0', url: '/f', channel: 5 },
      ],
    })
    expect(out?.windows.map((b) => b.channel)).toEqual(['dev', 'beta', 'release', 'release', 'release', 'release'])
  })

  it('channels из корня: порядок сервера, незнакомое и повторы выкинуты', () => {
    expect(parseSiteBuilds({ channels: ['dev', 'beta', 'release'] })?.channels).toEqual(['dev', 'beta', 'release'])
    expect(parseSiteBuilds({ channels: ['beta', 'x', 7, 'beta', 'release'] })?.channels).toEqual(['beta', 'release'])
  })

  it('channels нет, не список или пуст — только release', () => {
    expect(parseSiteBuilds({})?.channels).toEqual(['release'])
    expect(parseSiteBuilds({ channels: 'dev' })?.channels).toEqual(['release'])
    expect(parseSiteBuilds({ channels: [] })?.channels).toEqual(['release'])
    expect(parseSiteBuilds({ channels: ['x'] })?.channels).toEqual(['release'])
  })

  it('readChannel и readChannels по отдельности', () => {
    expect(readChannel('beta')).toBe('beta')
    expect(readChannel(undefined)).toBe('release')
    expect(readChannels(['dev'])).toEqual(['dev'])
  })
})

describe('главная: только релиз', () => {
  const builds: SiteBuilds = {
    windows: [
      build({ version: '0.6.0+9', channel: 'dev', current: true }),
      build({ version: '0.5.1', channel: 'beta', current: true }),
      build({ version: '0.5.0', channel: 'release', current: true }),
      build({ version: '0.4.0', channel: 'release' }),
    ],
    ios: [build({ version: '0.6.0', channel: 'dev', current: true })],
    android: [],
    channels: ['dev', 'beta', 'release'],
  }

  it('сборки dev и beta отбрасываются, порядок релизов сохраняется', () => {
    const out = releaseOnly(builds)
    expect(out.windows.map((b) => b.version)).toEqual(['0.5.0', '0.4.0'])
    expect(out.ios).toEqual([])
    expect(out.channels).toEqual(['release'])
  })
})


it('accepts only a verified current public Mac DMG at the exact first-party download path', () => {
  const base = { tag: 'macos-v1.2.0+71', version: '1.2.0+71', channel: 'release', current: true, size: 1024 }
  const parse = (url: string, extra = {}) => parseSiteBuilds({ macos: [{ ...base, url, ...extra }] })?.macos
  expect(parse('/downloads/release/Sonar.dmg')?.[0]?.url).toBe('/downloads/release/Sonar.dmg')
  expect(parse('https://try-sonar.ru/downloads/release/Sonar.dmg')?.[0]?.url).toBe('/downloads/release/Sonar.dmg')
  for (const url of ['/downloads/release/Sonar.app.tar.gz', 'https://github.com/x/Sonar.dmg',
    'https://attacker.example/downloads/release/Sonar.dmg', '/downloads/beta/Sonar.dmg',
    '/downloads/release/Sonar.dmg?token=x', '//try-sonar.ru/downloads/release/Sonar.dmg']) {
    expect(parse(url)).toEqual([])
  }
  expect(parse('/downloads/release/Sonar.dmg', { channel: 'beta' })).toEqual([])
  expect(parse('/downloads/release/Sonar.dmg', { channel: undefined })).toEqual([])
  expect(parse('/downloads/release/Sonar.dmg', { current: false })).toEqual([])
  expect(parseSiteBuilds({ windows: [], ios: [] })?.macos).toEqual([])
})
