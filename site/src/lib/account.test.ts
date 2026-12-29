import { describe, expect, it } from 'vitest'
import {
  DEFAULT_TAB,
  TAB_IDS,
  TELEGRAM_TTL_MS,
  apiErrorKind,
  avatarLetter,
  dayLabel,
  fillDate,
  errorCode,
  localImage,
  maskKey,
  moveTab,
  parseTabHash,
  profilePath,
  readApiKey,
  readProfile,
  readTelegramPoll,
  readTelegramStart,
  readUser,
  sinceLabel,
  tabHash,
} from './account'

describe('вкладки', () => {
  it('порядок — как в задании', () => {
    expect(TAB_IDS).toEqual(['profile', 'subscription', 'security', 'purchases', 'support', 'download'])
  })

  it('хэш разбирается в вкладку, всё чужое — «Профиль»', () => {
    expect(parseTabHash('#security')).toBe('security')
    expect(parseTabHash('#Download')).toBe('download')
    expect(parseTabHash('')).toBe(DEFAULT_TAB)
    expect(parseTabHash('#')).toBe(DEFAULT_TAB)
    expect(parseTabHash('#nope')).toBe(DEFAULT_TAB)
    expect(parseTabHash('#%E0%A4%A')).toBe(DEFAULT_TAB)
  })

  it('хвост после «/» вкладку не меняет: #support/12 — это «Поддержка»', () => {
    expect(parseTabHash('#support/12')).toBe('support')
    expect(parseTabHash('#Support%2F12')).toBe('support')
    expect(parseTabHash('#nope/12')).toBe(DEFAULT_TAB)
  })

  it('хэш и обратно', () => {
    for (const id of TAB_IDS) expect(parseTabHash(tabHash(id))).toBe(id)
  })

  it('стрелки идут по кругу, Home и End — в края', () => {
    expect(moveTab('profile', 'ArrowRight')).toBe('subscription')
    expect(moveTab('profile', 'ArrowLeft')).toBe('download')
    expect(moveTab('download', 'ArrowRight')).toBe('profile')
    expect(moveTab('security', 'Home')).toBe('profile')
    expect(moveTab('security', 'End')).toBe('download')
    expect(moveTab('security', 'Enter')).toBeNull()
  })
})

describe('картинки профиля', () => {
  it('свой адрес превращается в путь', () => {
    expect(localImage('https://try-sonar.ru/api/public/users/folzy/avatar?v=ab12')).toBe('/api/public/users/folzy/avatar?v=ab12')
    expect(localImage('https://try-sonar.ru/api/public/avatars/abcDEF0123456789abcDEF0123456789')).toBe('/api/public/avatars/abcDEF0123456789abcDEF0123456789')
    expect(localImage('https://www.try-sonar.ru/api/public/users/folzy/banner')).toBe('/api/public/users/folzy/banner')
    expect(localImage('/api/public/users/folzy/avatar')).toBe('/api/public/users/folzy/avatar')
  })

  it('чужой хост, http, не /api и мусор отбрасываются', () => {
    expect(localImage('https://evil.example/api/x')).toBeNull()
    expect(localImage('http://try-sonar.ru/api/x')).toBeNull()
    expect(localImage('https://try-sonar.ru/other')).toBeNull()
    expect(localImage('//evil.example/api/x')).toBeNull()
    expect(localImage('javascript:alert(1)')).toBeNull()
    expect(localImage(null)).toBeNull()
    expect(localImage('')).toBeNull()
  })
})

describe('профиль', () => {
  const user = {
    id: 'u1',
    login: 'folzy',
    username: 'folzy',
    display_name: 'Folzy',
    avatar_url: 'https://try-sonar.ru/api/public/users/folzy/avatar?v=1',
    created_at: 1_795_000_000_000,
  }

  it('пользователь читается; без ника его нет', () => {
    expect(readUser(user)).toEqual({
      username: 'folzy',
      login: 'folzy',
      displayName: 'Folzy',
      avatarUrl: '/api/public/users/folzy/avatar?v=1',
      createdAt: 1_795_000_000_000,
    })
    expect(readUser({ ...user, username: '' })).toBeNull()
    expect(readUser(null)).toBeNull()
    expect(readUser('x')).toBeNull()
  })

  it('пустое имя — ник, кривая дата — null', () => {
    const u = readUser({ ...user, display_name: '  ', created_at: 'вчера' })
    expect(u?.displayName).toBe('folzy')
    expect(u?.createdAt).toBeNull()
  })

  it('профиль со всем, без баннера и ключа, и без пользователя', () => {
    const full = readProfile({ user, banner_url: 'https://try-sonar.ru/api/public/users/folzy/banner', api_key: { key: 'snr_abc', created_at: 5 } })
    expect(full?.bannerUrl).toBe('/api/public/users/folzy/banner')
    expect(full?.apiKey).toEqual({ key: 'snr_abc', createdAt: 5 })
    const bare = readProfile({ user, banner_url: null, api_key: null })
    expect(bare?.bannerUrl).toBeNull()
    expect(bare?.apiKey).toBeNull()
    expect(readProfile({ banner_url: null })).toBeNull()
    expect(readProfile(null)).toBeNull()
  })

  it('ключ без строки key — не ключ', () => {
    expect(readApiKey({ key: '', created_at: 1 })).toBeNull()
    expect(readApiKey({ created_at: 1 })).toBeNull()
    expect(readApiKey({ key: 'snr_x' })).toEqual({ key: 'snr_x', createdAt: null })
  })

  it('буква вместо аватара — первая у имени, иначе у ника', () => {
    expect(avatarLetter({ displayName: 'ёжик', username: 'x' })).toBe('Ё')
    expect(avatarLetter({ displayName: '', username: 'folzy' })).toBe('F')
    expect(avatarLetter({ displayName: '😀 smile', username: 'x' })).toBe('😀')
  })

  it('маска ключа не выдаёт ни длину, ни тело', () => {
    const a = maskKey('snr_0123456789abcdef')
    const b = maskKey('snr_0123456789abcdef0123456789abcdef0123')
    expect(a).toBe(b)
    expect(a.startsWith('snr_')).toBe(true)
    expect(a).not.toContain('0123')
    expect(maskKey('plainkeywithoutprefix')).toMatch(/^•+$/)
  })
})

describe('ошибки API', () => {
  const err = (code: string) => ({ error: { code, message: 'x' } })

  it('код читается из общего формата', () => {
    expect(errorCode(err('too_many'))).toBe('too_many')
    expect(errorCode({})).toBe('')
    expect(errorCode(null)).toBe('')
    expect(errorCode({ error: 'строка' })).toBe('')
  })

  it('вход: неверный пароль, лимит, бан', () => {
    expect(apiErrorKind(401, err('bad_credentials'))).toBe('bad_credentials')
    expect(apiErrorKind(429, err('too_many'))).toBe('too_many')
    expect(apiErrorKind(429, null)).toBe('too_many')
    expect(apiErrorKind(403, err('account_banned'))).toBe('banned')
    expect(apiErrorKind(403, null)).toBe('banned')
  })

  it('нет сессии — unauthorized; сломанный запрос и 5xx — generic', () => {
    expect(apiErrorKind(401, err('unauthorized'))).toBe('unauthorized')
    expect(apiErrorKind(401, null)).toBe('unauthorized')
    expect(apiErrorKind(403, err('bad_origin'))).toBe('generic')
    expect(apiErrorKind(500, null)).toBe('generic')
    expect(apiErrorKind(400, err('bad_request'))).toBe('generic')
  })
})

describe('вход через Telegram', () => {
  const NOW = 1_800_000_000_000
  const ok = { request_id: 'abc_DEF-123', link: 'https://t.me/SonarBot?start=link_x', expires_at: NOW + 60_000 }

  it('ответ start читается', () => {
    expect(readTelegramStart(ok, NOW)).toEqual({ requestId: 'abc_DEF-123', link: ok.link, expiresAt: NOW + 60_000 })
  })

  it('срок в секундах приводится к мс, нет срока — 5 минут', () => {
    expect(readTelegramStart({ ...ok, expires_at: 1_800_000_060 }, NOW)?.expiresAt).toBe(1_800_000_060_000)
    expect(readTelegramStart({ ...ok, expires_at: undefined }, NOW)?.expiresAt).toBe(NOW + TELEGRAM_TTL_MS)
  })

  it('ссылка только на бота в Telegram', () => {
    expect(readTelegramStart({ ...ok, link: 'https://evil.example/?start=1' }, NOW)).toBeNull()
    expect(readTelegramStart({ ...ok, link: 'javascript:alert(1)' }, NOW)).toBeNull()
    expect(readTelegramStart({ ...ok, link: 'http://t.me/x' }, NOW)).toBeNull()
    expect(readTelegramStart({ ...ok, request_id: '../x' }, NOW)).toBeNull()
    expect(readTelegramStart(null, NOW)).toBeNull()
  })

  it('опрос: approved, отказ (rejected и denied), срок, остальное — ждём', () => {
    expect(readTelegramPoll({ status: 'approved' })).toBe('approved')
    expect(readTelegramPoll({ status: 'rejected' })).toBe('denied')
    expect(readTelegramPoll({ status: 'denied' })).toBe('denied')
    expect(readTelegramPoll({ status: 'expired' })).toBe('expired')
    expect(readTelegramPoll({ status: 'pending' })).toBe('pending')
    expect(readTelegramPoll({ status: 'что-то новое' })).toBe('pending')
    expect(readTelegramPoll(null)).toBe('pending')
  })
})

describe('даты и ссылки', () => {
  // 15 декабря 2026, полдень по UTC — в любом часовом поясе остаётся декабрём
  const MS = Date.UTC(2026, 11, 15, 12)

  it('«В Sonar с …»: месяц в падеже «с декабря», год после него', () => {
    expect(sinceLabel(MS, 'ru', 'UTC')).toBe('декабря 2026')
    expect(sinceLabel(MS, 'en', 'UTC')).toBe('December 2026')
    expect(sinceLabel(MS, 'uk', 'UTC')).toBe('грудня 2026')
    expect(sinceLabel(MS, 'de', 'UTC')).toBe('Dezember 2026')
    expect(sinceLabel(MS, 'pl', 'UTC')).toBe('grudnia 2026')
    expect(sinceLabel(MS, 'es', 'UTC')).toBe('diciembre de 2026')
  })

  it('дата за пределами JS не ломает разбор', () => {
    expect(readUser({ username: 'x', created_at: 9e15 })?.createdAt).toBeNull()
    expect(readApiKey({ key: 'snr_x', created_at: 9e15 })?.createdAt).toBeNull()
  })

  it('день создания ключа — полная дата языка страницы', () => {
    expect(dayLabel(MS, 'ru', 'UTC')).toBe('15 декабря 2026 г.')
    expect(dayLabel(MS, 'en', 'UTC')).toBe('December 15, 2026')
  })

  it('публичный профиль: русский — в корне, остальные — с языком', () => {
    expect(profilePath('ru', 'folzy')).toBe('/@folzy')
    expect(profilePath('en', 'folzy')).toBe('/en/@folzy')
    expect(profilePath('pl', '@Folzy')).toBe('/pl/@folzy')
    expect(profilePath('ru', 'не ник!')).toBeNull()
    expect(profilePath('ru', '')).toBeNull()
  })
})

describe('fillDate', () => {
  it('дата с точкой в конце не даёт двух точек', () => {
    expect(fillDate('до {date}. Дальше', '17 марта 2027 г.')).toBe('до 17 марта 2027 г. Дальше')
  })
  it('дата без точки — точка шаблона остаётся', () => {
    expect(fillDate('until {date}. Restart', 'March 17, 2027')).toBe('until March 17, 2027. Restart')
  })
  it('без точки после даты — просто подстановка', () => {
    expect(fillDate('до {date}: тариф', '17 марта 2027 г.')).toBe('до 17 марта 2027 г.: тариф')
  })
  it('настоящая дата ru и uk из dayLabel', () => {
    const ms = Date.UTC(2027, 2, 17, 12)
    expect(fillDate('до {date}.', dayLabel(ms, 'ru'))).not.toContain('..')
    expect(fillDate('до {date}.', dayLabel(ms, 'uk'))).not.toContain('..')
  })
})
