import { describe, expect, it } from 'vitest'
import type { SecurityDevice } from './account-security'
import {
  availablePlatforms,
  browserPlatform,
  buildsFor,
  channelChoices,
  defaultChannel,
  platformReason,
  sessionPlatforms,
  splitPlatforms,
  splitVersions,
} from './account-download'
import type { SiteBuild, SiteBuilds } from './builds-live'

const device = (over: Partial<SecurityDevice>): SecurityDevice => ({
  id: 'd1',
  name: 'Устройство',
  platform: 'windows',
  os: '',
  current: false,
  lastSeenAt: 1000,
  ...over,
})

const build = (version: string, current = false, channel: SiteBuild['channel'] = 'release'): SiteBuild => ({
  tag: `v${version}`,
  version,
  build: null,
  publishedAt: 0,
  size: 0,
  url: `/downloads/${version}`,
  current,
  channel,
})

const ALL = ['windows', 'ios'] as const

describe('платформа браузера', () => {
  it('iPhone, iPad и iPod — ios', () => {
    expect(browserPlatform('Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X)')).toBe('ios')
    expect(browserPlatform('Mozilla/5.0 (iPad; CPU OS 17_0 like Mac OS X)')).toBe('ios')
    expect(browserPlatform('Mozilla/5.0 (iPod touch; CPU iPhone OS 15_0 like Mac OS X)')).toBe('ios')
  })

  it('iPad с «настольным» сайтом (Macintosh + касания) — ios, Mac — только для выбора загрузки', () => {
    const mac = 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15'
    expect(browserPlatform(mac, 5)).toBe('ios')
    expect(browserPlatform(mac, 0)).toBeNull()
    expect(browserPlatform(mac, 0, true)).toBe('macos')
    expect(browserPlatform(mac, 5, true)).toBe('ios')
  })

  it('Android и Windows', () => {
    expect(browserPlatform('Mozilla/5.0 (Linux; Android 14; Pixel 8) Chrome/120 Mobile')).toBe('android')
    expect(browserPlatform('Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/120')).toBe('windows')
  })

  it('Linux и пустая строка — null', () => {
    expect(browserPlatform('Mozilla/5.0 (X11; Linux x86_64) Firefox/121')).toBeNull()
    expect(browserPlatform('')).toBeNull()
  })
})

describe('какие платформы доступны', () => {
  const builds: SiteBuilds = { windows: [build('0.4.0', true)], ios: [build('0.2.0', true)], android: [], channels: ['release'] }

  it('платформа без сборки пропускается', () => {
    expect(availablePlatforms(builds)).toEqual(['windows', 'ios'])
    expect(availablePlatforms({ ...builds, ios: [] })).toEqual(['windows'])
  })

  it('появилась сборка Android — платформа в списке последней', () => {
    expect(availablePlatforms({ ...builds, android: [build('0.1.0', true)] })).toEqual(['windows', 'ios', 'android'])
  })

  it('канал по умолчанию — релиз: сборки релиза в порядке сервера', () => {
    expect(buildsFor(builds, 'windows')).toEqual(builds.windows)
    expect(buildsFor(builds, 'windows', 'release')).toEqual(builds.windows)
  })
})

describe('каналы', () => {
  const mixed: SiteBuilds = {
    windows: [build('0.6.0+9', true, 'dev'), build('0.5.1', true, 'beta'), build('0.5.0', true), build('0.4.0')],
    ios: [build('0.6.0', true, 'dev')],
    android: [],
    channels: ['dev', 'beta', 'release'],
  }

  it('buildsFor отдаёт только сборки выбранного канала', () => {
    expect(buildsFor(mixed, 'windows', 'dev').map((b) => b.version)).toEqual(['0.6.0+9'])
    expect(buildsFor(mixed, 'windows', 'beta').map((b) => b.version)).toEqual(['0.5.1'])
    expect(buildsFor(mixed, 'windows', 'release').map((b) => b.version)).toEqual(['0.5.0', '0.4.0'])
    expect(buildsFor(mixed, 'ios', 'release')).toEqual([])
  })

  it('платформа без сборок в канале не попадает в список', () => {
    expect(availablePlatforms(mixed, 'release')).toEqual(['windows'])
    expect(availablePlatforms(mixed, 'dev')).toEqual(['windows', 'ios'])
    expect(availablePlatforms(mixed, 'beta')).toEqual(['windows'])
  })

  it('по умолчанию — старший канал зрителя (первый в ответе)', () => {
    expect(defaultChannel(mixed)).toBe('dev')
    expect(defaultChannel({ ...mixed, channels: ['beta', 'release'] })).toBe('beta')
    expect(defaultChannel({ ...mixed, channels: ['release'] })).toBe('release')
    expect(defaultChannel({ ...mixed, channels: [] })).toBe('release')
  })

  it('сегменты — каналы зрителя в порядке «релиз, бета, dev»; один канал — без переключателя', () => {
    expect(channelChoices(mixed)).toEqual(['release', 'beta', 'dev'])
    expect(channelChoices({ ...mixed, channels: ['beta', 'release'] })).toEqual(['release', 'beta'])
    expect(channelChoices({ ...mixed, channels: ['release'] })).toEqual([])
  })
})

describe('платформы живых сессий', () => {
  it('браузерные и незнакомые не считаются, порядок — по свежести', () => {
    const list = [
      device({ id: 'a', platform: 'windows', lastSeenAt: 100 }),
      device({ id: 'b', platform: 'browser', lastSeenAt: 900 }),
      device({ id: 'c', platform: 'other', lastSeenAt: 800 }),
      device({ id: 'd', platform: 'ios', lastSeenAt: 500 }),
    ]
    expect(sessionPlatforms(list)).toEqual(['ios', 'windows'])
  })

  it('у платформы берётся самая свежая сессия; без времени — в конец', () => {
    const list = [
      device({ id: 'a', platform: 'windows', lastSeenAt: 100 }),
      device({ id: 'b', platform: 'ios', lastSeenAt: null }),
      device({ id: 'c', platform: 'windows', lastSeenAt: 700 }),
      device({ id: 'd', platform: 'ios', lastSeenAt: 300 }),
    ]
    expect(sessionPlatforms(list)).toEqual(['windows', 'ios'])
  })
})

describe('порядок строк', () => {
  it('нет сессий и браузер незнакомый — всё в «Других»', () => {
    expect(splitPlatforms([], null, ALL)).toEqual({ mine: [], other: ['windows', 'ios'] })
  })

  it('браузер совпал с сессией — платформа одна, наверху', () => {
    const sessions = [device({ platform: 'ios' }), device({ id: 'x', platform: 'windows', lastSeenAt: 5000 })]
    expect(splitPlatforms(sessions, 'ios', ALL)).toEqual({ mine: ['ios', 'windows'], other: [] })
  })

  it('браузер — первым, даже если сессия свежее', () => {
    const sessions = [device({ platform: 'windows', lastSeenAt: 9000 })]
    expect(splitPlatforms(sessions, 'ios', ALL)).toEqual({ mine: ['ios', 'windows'], other: [] })
  })

  it('Mac или Linux в браузере: наверху только платформы сессий', () => {
    const sessions = [device({ platform: 'ios' })]
    expect(splitPlatforms(sessions, browserPlatform('Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)'), ALL)).toEqual({
      mine: ['ios'],
      other: ['windows'],
    })
  })

  it('Android без сборки нигде не показывается', () => {
    const sessions = [device({ platform: 'android' })]
    expect(splitPlatforms(sessions, 'android', ALL)).toEqual({ mine: [], other: ['windows', 'ios'] })
  })

  it('Android со сборкой — наверху, если человек на нём', () => {
    const sessions = [device({ platform: 'android' })]
    expect(splitPlatforms(sessions, null, ['windows', 'ios', 'android'])).toEqual({ mine: ['android'], other: ['windows', 'ios'] })
    expect(splitPlatforms([], 'android', ['windows', 'ios', 'android'])).toEqual({ mine: ['android'], other: ['windows', 'ios'] })
  })

  it('сборок нет совсем — пусто', () => {
    expect(splitPlatforms([device({ platform: 'windows' })], 'windows', [])).toEqual({ mine: [], other: [] })
  })
})

describe('почему платформа наверху', () => {
  it('открыт сайт с этой платформы — «с этого устройства»', () => {
    expect(platformReason('ios', [], 'ios')).toEqual({ kind: 'here' })
    expect(platformReason('ios', [device({ platform: 'ios', name: 'iPhone 15' })], 'ios')).toEqual({ kind: 'here' })
  })

  it('иначе — имя последнего по времени устройства этой платформы', () => {
    const sessions = [
      device({ id: 'a', platform: 'windows', name: 'Старый ПК', lastSeenAt: 100 }),
      device({ id: 'b', platform: 'windows', name: 'Рабочий ПК', lastSeenAt: 900 }),
      device({ id: 'c', platform: 'ios', name: 'iPhone', lastSeenAt: 999 }),
    ]
    expect(platformReason('windows', sessions, null)).toEqual({ kind: 'device', name: 'Рабочий ПК' })
  })

  it('ни браузера, ни входа — причины нет', () => {
    expect(platformReason('windows', [device({ platform: 'ios' })], 'ios')).toBeNull()
  })
})

describe('версии платформы', () => {
  it('текущая — помеченная сервером, остальные — в порядке сервера', () => {
    const out = splitVersions([build('0.3.2'), build('0.4.0', true), build('0.3.1')])
    expect(out.current?.version).toBe('0.4.0')
    expect(out.older.map((b) => b.version)).toEqual(['0.3.2', '0.3.1'])
  })

  it('пометки нет — текущая первая', () => {
    const out = splitVersions([build('0.4.0'), build('0.3.2')])
    expect(out.current?.version).toBe('0.4.0')
    expect(out.older.map((b) => b.version)).toEqual(['0.3.2'])
  })

  it('пустой список — нет текущей и старых', () => {
    expect(splitVersions([])).toEqual({ current: null, older: [] })
  })
})


it('Mac appears only when a public verified installer exists, never in beta/dev', () => {
  const b: SiteBuilds = { windows: [], ios: [], android: [], macos: [build('1.2.0', true)], channels: ['dev','release'] }
  expect(availablePlatforms(b, 'release')).toEqual(['macos'])
  expect(availablePlatforms(b, 'dev')).toEqual([])
  expect(splitPlatforms([], 'macos', availablePlatforms(b))).toEqual({ mine: ['macos'], other: [] })
})
