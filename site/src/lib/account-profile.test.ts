import { afterEach, describe, expect, it, vi } from 'vitest'
import { encode } from 'uqr'
import { qrPath, readProfileExtras, readReferral, rublesLabel, seatsLabel, shareLink, subscriptionCard, telegramLabel } from './account-profile'
import { NO_DEEP, type DeepStatus } from './account-subscription'

const NOW = Date.UTC(2026, 11, 7, 12)
const DAY = 24 * 60 * 60 * 1000
const tpl = { until: 'до {date}', seat: 'Место в подписке друга до {date}', none: 'Не подключена' }
const own: DeepStatus = { deep: true, plan: 'echo', until: NOW + 30 * DAY, via: 'own' }
const seat: DeepStatus = { deep: true, plan: 'pod', until: NOW + 10 * DAY, via: 'seat' }

describe('разбор профиля: Telegram, места, подписка', () => {
  it('читает привязанный Telegram, места и подписку', () => {
    const got = readProfileExtras({
      user: { telegram: { id: 1, username: 'cocainemodel' }, subscription: { deep: true, plan: 'echo', until: 5, via: 'own' } },
      seats: { used: 1, total: 2 },
    })
    expect(got).toEqual({
      telegram: { username: 'cocainemodel' },
      seats: { used: 1, total: 2 },
      deep: { deep: true, plan: 'echo', until: 5, via: 'own' },
    })
  })

  it('Telegram без @имени — привязан, имени нет; @ в начале срезается', () => {
    expect(readProfileExtras({ user: { telegram: { id: 1, username: null } } }).telegram).toEqual({ username: null })
    expect(readProfileExtras({ user: { telegram: { id: 1, username: '@abc' } } }).telegram).toEqual({ username: 'abc' })
    expect(readProfileExtras({ user: { telegram: null } }).telegram).toBeNull()
  })

  it('мест нет, нулевой тариф и мусор — без мест; занято не больше, чем всего', () => {
    expect(readProfileExtras({ user: {}, seats: null }).seats).toBeNull()
    expect(readProfileExtras({ user: {}, seats: { used: 0, total: 0 } }).seats).toBeNull()
    expect(readProfileExtras({ user: {}, seats: { used: 'x', total: 2 } }).seats).toBeNull()
    expect(readProfileExtras({ user: {}, seats: { used: -1, total: 2 } }).seats).toBeNull()
    expect(readProfileExtras({ user: {}, seats: { used: 5, total: 2 } }).seats).toEqual({ used: 2, total: 2 })
  })

  it('кривой ответ — ничего нет, не падает', () => {
    for (const bad of [null, undefined, 'x', [], 5]) {
      expect(readProfileExtras(bad)).toEqual({ telegram: null, seats: null, deep: NO_DEEP })
    }
  })
})

describe('подписи', () => {
  it('места: «1 из 2»', () => {
    expect(seatsLabel({ used: 1, total: 2 }, '{used} из {total}')).toBe('1 из 2')
  })

  it('Telegram: @имя, привязан без имени, не привязан', () => {
    expect(telegramLabel({ username: 'abc' }, 'Привязан', 'Не привязан')).toBe('@abc')
    expect(telegramLabel({ username: null }, 'Привязан', 'Не привязан')).toBe('Привязан')
    expect(telegramLabel(null, 'Привязан', 'Не привязан')).toBe('Не привязан')
  })
})

describe('карточка подписки', () => {
  it('своя подписка: срок и «Продлить»', () => {
    expect(subscriptionCard(own, NOW, 'ru', true, tpl, 'UTC')).toEqual({ line: 'до 6 января 2027 г.', action: 'renew' })
  })

  it('оплата выключена на сервере — кнопки нет, подпись остаётся', () => {
    expect(subscriptionCard(own, NOW, 'ru', false, tpl, 'UTC')).toEqual({ line: 'до 6 января 2027 г.', action: null })
    expect(subscriptionCard(NO_DEEP, NOW, 'ru', false, tpl, 'UTC')).toEqual({ line: 'Не подключена', action: null })
  })

  it('подписки нет — «Не подключена» и «Подключить»', () => {
    expect(subscriptionCard(NO_DEEP, NOW, 'ru', true, tpl, 'UTC')).toEqual({ line: 'Не подключена', action: 'connect' })
  })

  it('кончившаяся подписка — как будто её нет', () => {
    const ended: DeepStatus = { ...own, until: NOW - DAY }
    expect(subscriptionCard(ended, NOW, 'ru', true, tpl, 'UTC').action).toBe('connect')
    expect(subscriptionCard(ended, NOW, 'ru', true, tpl, 'UTC').line).toBe('Не подключена')
  })

  it('место в подписке друга: продлевать нечего, можно подключить свою', () => {
    expect(subscriptionCard(seat, NOW, 'ru', true, tpl, 'UTC')).toEqual({
      line: 'Место в подписке друга до 17 декабря 2026 г.',
      action: 'connect',
    })
  })
})

describe('«Приглашения»: ответ /web/referral', () => {
  const ok = { code: 'ABC234', link: 'https://try-sonar.ru/?ref=ABC234', invited: 5, paid: 2, balance: 1250.5 }

  it('читает код, ссылку и цифры', () => {
    expect(readReferral(ok)).toEqual(ok)
  })

  it('без приглашённых — нули', () => {
    expect(readReferral({ ...ok, invited: 0, paid: 0, balance: 0 })).toEqual({ ...ok, invited: 0, paid: 0, balance: 0 })
  })

  it('кривой код или не объект — null', () => {
    for (const bad of [null, undefined, 'x', [], 5, {}, { ...ok, code: 'abc234' }, { ...ok, code: 'ABC' }, { ...ok, code: 7 }])
      expect(readReferral(bad)).toBeNull()
  })

  it('чужая или битая ссылка заменяется своей, цифры-мусор — нулями', () => {
    const own = 'https://try-sonar.ru/?ref=ABC234'
    expect(readReferral({ ...ok, link: 'http://try-sonar.ru/?ref=ABC234' })?.link).toBe(own)
    expect(readReferral({ ...ok, link: 'https://try-sonar.ru/?ref=ZZZ222' })?.link).toBe(own)
    expect(readReferral({ ...ok, link: 'javascript:alert(1)' })?.link).toBe(own)
    expect(readReferral({ ...ok, link: null })?.link).toBe(own)
    expect(readReferral({ ...ok, invited: -1, paid: 'x', balance: NaN })).toMatchObject({ invited: 0, paid: 0, balance: 0 })
    expect(readReferral({ ...ok, balance: -5 })?.balance).toBe(0)
  })

  it('чужой домен (https, тот же ref) не принимается', () => {
    const own = 'https://try-sonar.ru/?ref=ABC234'
    expect(readReferral({ ...ok, link: 'https://evil.example/?ref=ABC234' })?.link).toBe(own)
    expect(readReferral({ ...ok, link: 'https://try-sonar.ru.evil.example/?ref=ABC234' })?.link).toBe(own)
  })

  describe('адрес, где открыт кабинет', () => {
    afterEach(() => vi.unstubAllGlobals())

    it('ссылка с origin страницы принимается', () => {
      vi.stubGlobal('location', { origin: 'https://staging.try-sonar.ru' })
      const link = 'https://staging.try-sonar.ru/?ref=ABC234'
      expect(readReferral({ ...ok, link })?.link).toBe(link)
      expect(readReferral({ ...ok, link: 'https://evil.example/?ref=ABC234' })?.link).toBe('https://try-sonar.ru/?ref=ABC234')
    })
  })

  it('баланс — рубли по правилам языка', () => {
    const norm = (s: string) => s.replace(/[\u00a0\u202f]/g, ' ')
    expect(norm(rublesLabel(1250, 'ru'))).toBe('1 250 ₽')
    expect(norm(rublesLabel(99.5, 'ru'))).toBe('99,5 ₽')
    expect(norm(rublesLabel(0, 'en'))).toBe('0 ₽')
    expect(norm(rublesLabel(1250, 'en'))).toBe('1,250 ₽')
  })
})

describe('QR-код ссылки', () => {
  it('путь собирает полосы подряд идущих модулей', () => {
    expect(qrPath([[true, true, false], [false, true, false], [false, false, false]], 1)).toEqual({
      size: 5,
      d: 'M1 1h2v1h-2zM2 2h1v1h-1z',
    })
  })

  it('пустая матрица — пустой путь', () => {
    expect(qrPath([], 2)).toEqual({ size: 4, d: '' })
  })

  it('настоящая ссылка кодируется в квадрат, и путь не пуст', () => {
    const { data } = encode('https://try-sonar.ru/?ref=ABC234', { ecc: 'M', border: 0 })
    expect(data.length).toBeGreaterThan(20)
    expect(data.every((row) => row.length === data.length)).toBe(true)
    const { size, d } = qrPath(data)
    expect(size).toBe(data.length + 8)
    expect(d.startsWith('M')).toBe(true)
  })
})

describe('«Поделиться»', () => {
  const url = 'https://try-sonar.ru/?ref=ABC234'
  const copied: string[] = []
  const copy = async (s: string) => void copied.push(s)

  it('есть окно шаринга — оно и открывается, копировать не нужно', async () => {
    copied.length = 0
    const seen: unknown[] = []
    expect(await shareLink(url, 'Sonar', { share: async (d) => void seen.push(d), copy })).toBe('shared')
    expect(seen).toEqual([{ title: 'Sonar', url }])
    expect(copied).toEqual([])
  })

  it('нет окна шаринга — копируем', async () => {
    copied.length = 0
    expect(await shareLink(url, 'Sonar', { copy })).toBe('copied')
    expect(copied).toEqual([url])
  })

  it('закрыл окно — это не ошибка и не копирование', async () => {
    copied.length = 0
    const share = async () => Promise.reject(new DOMException('закрыто', 'AbortError'))
    expect(await shareLink(url, 'Sonar', { share, copy })).toBe('cancelled')
    expect(copied).toEqual([])
  })

  it('окно не открылось по другой причине — копируем; копирование тоже не вышло — failed', async () => {
    copied.length = 0
    const share = async () => Promise.reject(new DOMException('нельзя', 'NotAllowedError'))
    expect(await shareLink(url, 'Sonar', { share, copy })).toBe('copied')
    expect(await shareLink(url, 'Sonar', { copy: () => Promise.reject(new Error('нет')) })).toBe('failed')
  })
})
