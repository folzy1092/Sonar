import { describe, expect, it } from 'vitest'
import { readProfileExtras, seatsLabel, subscriptionCard, telegramLabel } from './account-profile'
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
