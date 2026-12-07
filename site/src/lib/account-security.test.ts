import { describe, expect, it } from 'vitest'
import { NO_DEEP } from './account-subscription'
import {
  PASSWORD_MIN,
  PRIVACY_FIELDS,
  deleteDeepNote,
  lastSeenLabel,
  nickMatches,
  passwordProblem,
  privacyChoice,
  readDevices,
  readLinkStart,
  readLinkedAccount,
  readMeAccount,
  readPrivacy,
  readSecurityAccount,
  securityErrorKey,
  sortDevices,
  type SecurityDevice,
} from './account-security'

const err = (code: string) => ({ error: { code, message: 'x' } })

describe('аккаунт', () => {
  it('пароль и Telegram читаются из user', () => {
    const user = { username: 'folzy', has_password: true, telegram: { id: 1, username: 'cocainemodel' } }
    expect(readSecurityAccount(user)).toEqual({ username: 'folzy', hasPassword: true, telegramLinked: true, telegramName: 'cocainemodel', deep: NO_DEEP })
  })

  it('Telegram без ника — привязан, имени нет; «@» срезается', () => {
    expect(readSecurityAccount({ username: 'a', telegram: { id: 1, username: null } })).toMatchObject({ telegramLinked: true, telegramName: '' })
    expect(readSecurityAccount({ username: 'a', telegram: { id: 1, username: '@tg' } })?.telegramName).toBe('tg')
  })

  it('нет telegram и has_password — не привязан и без пароля', () => {
    expect(readSecurityAccount({ username: 'a' })).toMatchObject({ hasPassword: false, telegramLinked: false })
    expect(readSecurityAccount({ username: 'a', has_password: 'yes', telegram: 5 })).toMatchObject({ hasPassword: false, telegramLinked: false })
  })

  it('без ника или не объект — null', () => {
    expect(readSecurityAccount({ has_password: true })).toBeNull()
    expect(readSecurityAccount(null)).toBeNull()
    expect(readSecurityAccount([])).toBeNull()
  })

  it('тело /web/me и approved опроса берут user', () => {
    const body = { user: { username: 'a', has_password: true }, device_id: 'web_1' }
    expect(readMeAccount(body)?.hasPassword).toBe(true)
    expect(readLinkedAccount({ status: 'approved', user: { username: 'a', telegram: { id: 2, username: 'x' } } })?.telegramName).toBe('x')
    expect(readMeAccount({ user: 5 })).toBeNull()
  })

  it('ссылка привязки — только на бота', () => {
    const ok = readLinkStart({ request_id: 'abc', link: 'https://t.me/SonarBot?start=tg_abc', expires_at: 1_800_000_000_000 }, 0)
    expect(ok).toMatchObject({ requestId: 'abc', link: 'https://t.me/SonarBot?start=tg_abc' })
    expect(readLinkStart({ request_id: 'abc', link: 'https://evil.example/x' }, 0)).toBeNull()
  })
})

describe('новый пароль', () => {
  it(`короче ${PASSWORD_MIN} символов — слишком короткий`, () => {
    expect(passwordProblem('1234567')).toBe('short')
    expect(passwordProblem('')).toBe('short')
  })

  it(`ровно ${PASSWORD_MIN} символов — подходит`, () => {
    expect(passwordProblem('12345678')).toBeNull()
  })

  it('длину считаем по символам, а не по байтам', () => {
    expect(passwordProblem('пароль')).toBe('short')
    expect(passwordProblem('парольпа')).toBeNull()
  })

  it('пробелы — тоже символы, пароль не обрезается', () => {
    expect(passwordProblem('        ')).toBeNull()
    expect(passwordProblem('  abc  ')).toBe('short')
  })

  it('нормальный пароль — без замечаний', () => {
    expect(passwordProblem('correct-horse')).toBeNull()
  })
})

describe('ошибки по коду', () => {
  it('коды сервера', () => {
    expect(securityErrorKey(403, err('no_password'), 'unlink')).toBe('no_password')
    expect(securityErrorKey(403, err('session_too_new'))).toBe('session_too_new')
    expect(securityErrorKey(400, err('confirm_mismatch'), 'delete')).toBe('confirm_mismatch')
    expect(securityErrorKey(400, err('password_short'), 'password')).toBe('password_short')
    expect(securityErrorKey(429, err('too_many'), 'delete')).toBe('too_many')
    expect(securityErrorKey(429, null)).toBe('too_many')
  })

  it('неверный пароль: в форме смены — старый, при удалении — «пароль»', () => {
    expect(securityErrorKey(403, err('bad_password'), 'password')).toBe('bad_old_password')
    expect(securityErrorKey(403, err('bad_password'), 'delete')).toBe('bad_password')
  })

  it('нет сессии или бан — выход на вход', () => {
    expect(securityErrorKey(401, err('unauthorized'))).toBe('unauthorized')
    expect(securityErrorKey(401, null)).toBe('unauthorized')
    expect(securityErrorKey(403, err('account_banned'))).toBe('unauthorized')
  })

  it('bad_origin, 500 и мусор — общий текст', () => {
    expect(securityErrorKey(403, err('bad_origin'))).toBe('generic')
    expect(securityErrorKey(500, null)).toBe('generic')
    expect(securityErrorKey(400, err('bad_request'), 'delete')).toBe('generic')
  })
})

describe('приватность', () => {
  it('12 ключей без повторов, у каждого умолчание из допустимых', () => {
    expect(PRIVACY_FIELDS).toHaveLength(12)
    expect(new Set(PRIVACY_FIELDS.map((f) => f.key)).size).toBe(12)
    for (const f of PRIVACY_FIELDS) {
      expect(f.key.startsWith('privacy.')).toBe(true)
      expect(f.allowed).toContain(f.default)
    }
  })

  it('«fof» только у заявок в друзья, «everyone» не у messages и queue_add', () => {
    const fof = PRIVACY_FIELDS.filter((f) => f.allowed.includes('fof')).map((f) => f.key)
    expect(fof).toEqual(['privacy.friend_requests'])
    for (const key of ['privacy.messages', 'privacy.queue_add']) {
      expect(PRIVACY_FIELDS.find((f) => f.key === key)?.allowed).toEqual(['friends', 'nobody'])
    }
  })

  it('значения читаются, недопустимое — умолчание ключа', () => {
    const got = readPrivacy({ 'privacy.messages': 'everyone', 'privacy.stats': 'nobody', 'privacy.likes': 5 })
    expect(got?.['privacy.messages']).toBe('friends')
    expect(got?.['privacy.stats']).toBe('nobody')
    expect(got?.['privacy.likes']).toBe('everyone')
    expect(Object.keys(got ?? {})).toHaveLength(12)
  })

  it('не объект — null', () => {
    expect(readPrivacy(null)).toBeNull()
    expect(readPrivacy([])).toBeNull()
  })

  it('выбор из селекта проверяется по ключу', () => {
    expect(privacyChoice('privacy.friend_requests', 'fof')).toBe('fof')
    expect(privacyChoice('privacy.likes', 'fof')).toBeNull()
    expect(privacyChoice('privacy.nope', 'everyone')).toBeNull()
  })
})

describe('устройства', () => {
  const dev = (over: Partial<SecurityDevice>): SecurityDevice => ({
    id: 'd',
    name: 'Устройство',
    platform: 'windows',
    os: '',
    current: false,
    lastSeenAt: null,
    ...over,
  })

  it('разбор: платформа, ОС, текущее; битое пропускаем', () => {
    const list = readDevices([
      { id: 'a', name: 'Windows 11 (Folzy)', platform: 'windows', os: 'Windows 11', current: true, last_seen_at: 1_700_000_000_000 },
      { id: 'web_1', name: 'Safari · iPhone', platform: 'browser', os: null, last_seen_at: 5 },
      { name: 'без id' },
      'мусор',
      { id: 'x', platform: 'symbian' },
    ])
    expect(list?.map((d) => d.id)).toEqual(['a', 'web_1', 'x'])
    expect(list?.[0]).toMatchObject({ platform: 'windows', os: 'Windows 11', current: true })
    expect(list?.[1]).toMatchObject({ platform: 'browser', os: '' })
    expect(list?.[2]).toMatchObject({ platform: 'other', name: 'x', lastSeenAt: null })
  })

  it('не массив — null', () => {
    expect(readDevices({})).toBeNull()
    expect(readDevices(null)).toBeNull()
  })

  it('сортировка: текущее первым, дальше свежие; без времени — в конце; исходник цел', () => {
    const input = [
      dev({ id: 'old', lastSeenAt: 10 }),
      dev({ id: 'none' }),
      dev({ id: 'new', lastSeenAt: 90 }),
      dev({ id: 'me', current: true, lastSeenAt: 1 }),
    ]
    expect(sortDevices(input).map((d) => d.id)).toEqual(['me', 'new', 'old', 'none'])
    expect(input.map((d) => d.id)).toEqual(['old', 'none', 'new', 'me'])
  })

  it('равное время — порядок сервера', () => {
    const input = [dev({ id: 'a', lastSeenAt: 5 }), dev({ id: 'b', lastSeenAt: 5 })]
    expect(sortDevices(input).map((d) => d.id)).toEqual(['a', 'b'])
  })
})

describe('«был в сети»', () => {
  const tpl = { justNow: 'только что', today: 'сегодня в {time}', yesterday: 'вчера в {time}' }
  const utc = 'UTC'
  const now = Date.UTC(2026, 11, 7, 15, 0)

  it('минута назад и время из будущего — «только что»', () => {
    expect(lastSeenLabel(now - 60_000, now, 'ru', tpl, utc)).toBe('только что')
    expect(lastSeenLabel(now + 60_000, now, 'ru', tpl, utc)).toBe('только что')
  })

  it('сегодня — со временем', () => {
    expect(lastSeenLabel(Date.UTC(2026, 11, 7, 9, 5), now, 'ru', tpl, utc)).toBe('сегодня в 09:05')
  })

  it('вчера — по календарю, а не по 24 часам', () => {
    expect(lastSeenLabel(Date.UTC(2026, 11, 6, 23, 50), Date.UTC(2026, 11, 7, 0, 10), 'ru', tpl, utc)).toBe('вчера в 23:50')
  })

  it('раньше — дата', () => {
    expect(lastSeenLabel(Date.UTC(2026, 11, 1, 10, 0), now, 'ru', tpl, utc)).toBe('1 декабря 2026 г.')
    expect(lastSeenLabel(Date.UTC(2026, 11, 1, 10, 0), now, 'en', tpl, utc)).toBe('December 1, 2026')
  })

  it('часовой пояс сдвигает границу суток', () => {
    // 22:30 UTC 6 декабря — уже 7-е в Москве (UTC+3)
    expect(lastSeenLabel(Date.UTC(2026, 11, 6, 22, 30), now, 'ru', tpl, 'Europe/Moscow')).toBe('сегодня в 01:30')
  })
})

describe('подтверждение ника', () => {
  it('без учёта регистра, пробелов и «@»', () => {
    expect(nickMatches('Folzy', 'folzy')).toBe(true)
    expect(nickMatches('  @FOLZY ', 'folzy')).toBe(true)
    expect(nickMatches('@@folzy', 'Folzy')).toBe(true)
  })

  it('чужой, неполный и пустой — нет', () => {
    expect(nickMatches('folz', 'folzy')).toBe(false)
    expect(nickMatches('', 'folzy')).toBe(false)
    expect(nickMatches('@', '')).toBe(false)
    expect(nickMatches('fol zy', 'folzy')).toBe(false)
  })
})

describe('предупреждение про Deep при удалении', () => {
  const now = Date.UTC(2026, 11, 7)
  const until = Date.UTC(2027, 0, 15, 12)
  const tpl = 'Deep до {date}'
  const sub = (over: Record<string, unknown>) =>
    readSecurityAccount({ username: 'a', subscription: { deep: true, plan: 'pod', until, via: 'own', ...over } })!.deep

  it('подписка читается из user.subscription', () => {
    expect(readSecurityAccount({ username: 'a', subscription: { deep: true, plan: 'pod', until, via: 'own' } })?.deep).toEqual({
      deep: true,
      plan: 'pod',
      until,
      via: 'own',
    })
    expect(readSecurityAccount({ username: 'a' })?.deep).toEqual(NO_DEEP)
  })

  it('своя живая подписка — срок в тексте', () => {
    expect(deleteDeepNote(sub({}), now, 'ru', tpl)).toBe('Deep до 15 января 2027 г.')
    expect(deleteDeepNote(sub({}), now, 'en', tpl)).toBe('Deep до January 15, 2027')
  })

  it('подписки нет, кончилась или место в чужой — пусто', () => {
    expect(deleteDeepNote(NO_DEEP, now, 'ru', tpl)).toBe('')
    expect(deleteDeepNote(sub({ until: now - 1 }), now, 'ru', tpl)).toBe('')
    expect(deleteDeepNote(sub({ via: 'seat' }), now, 'ru', tpl)).toBe('')
    expect(deleteDeepNote(sub({ deep: false }), now, 'ru', tpl)).toBe('')
  })
})
