import { describe, expect, it } from 'vitest'
import {
  NO_DEEP,
  activeOwn,
  allowedPlan,
  contextLine,
  hasLockedPlans,
  isPlanLocked,
  orderErrorKey,
  payLabel,
  readAccountSession,
  readDeepStatus,
  startingPlan,
  summaryLine,
  type DeepStatus,
} from './account-subscription'
import { findPeriod, findPlan, rub, type PlanId } from './plans'

const NOW = Date.UTC(2026, 11, 7, 12)
const DAY = 24 * 60 * 60 * 1000
const own = (plan: PlanId, until = NOW + 30 * DAY): DeepStatus => ({ deep: true, plan, until, via: 'own' })
const seat: DeepStatus = { deep: true, plan: 'pod', until: NOW + 10 * DAY, via: 'seat' }

const tpl = { own: 'Sonar Deep до {date}', active: 'Sonar Deep активна', current: 'Текущий тариф {plan} до {date}', currentUnknown: 'Текущий тариф: {plan}', next: 'Затем {plan} с {date}', seat: 'Место в подписке друга до {date}', none: 'Подписки нет' }

describe('разбор подписки из /api/web/me', () => {
  it('читает свою подписку', () => {
    expect(readDeepStatus({ deep: true, plan: 'echo', until: 123, via: 'own', limits: true })).toEqual({
      deep: true,
      plan: 'echo',
      until: 123,
      via: 'own',
    })
  })

  it('нет подписки, кривое поле и подписка без срока — «подписки нет»', () => {
    expect(readDeepStatus({ deep: false, plan: null, until: null, via: null })).toEqual(NO_DEEP)
    expect(readDeepStatus(null)).toEqual(NO_DEEP)
    expect(readDeepStatus('x')).toEqual(NO_DEEP)
    expect(readDeepStatus({ deep: true, plan: 'echo', until: null, via: 'own' })).toEqual(NO_DEEP)
    expect(readDeepStatus({ deep: true, plan: 'echo', until: 5, via: 'family' })).toEqual(NO_DEEP)
  })

  it('неизвестный тариф не ломает разбор: тариф пустой', () => {
    expect(readDeepStatus({ deep: true, plan: 'mega', until: 5, via: 'seat' }).plan).toBeNull()
  })

  it('сессия: ник и подписка; без ника сессии нет', () => {
    const raw = { user: { username: 'folzy', subscription: { deep: true, plan: 'pod', until: 9, via: 'own' } } }
    expect(readAccountSession(raw)).toEqual({ username: 'folzy', deep: { deep: true, plan: 'pod', until: 9, via: 'own' } })
    expect(readAccountSession({ user: { username: 'a_b' } })?.deep).toEqual(NO_DEEP)
    expect(readAccountSession({ user: {} })).toBeNull()
    expect(readAccountSession(null)).toBeNull()
  })
})

describe('какие тарифы закрыты', () => {
  it('своя подписка Pod: Ping и Echo закрыты, Pod и Fleet открыты', () => {
    const status = own('pod')
    expect(isPlanLocked('ping', status, NOW)).toBe(true)
    expect(isPlanLocked('echo', status, NOW)).toBe(true)
    expect(isPlanLocked('pod', status, NOW)).toBe(false)
    expect(isPlanLocked('fleet', status, NOW)).toBe(false)
    expect(hasLockedPlans(status, NOW)).toBe(true)
  })

  it('Ping в своей подписке — закрытых нет', () => {
    expect(hasLockedPlans(own('ping'), NOW)).toBe(false)
  })

  it('кончившаяся подписка ничего не закрывает', () => {
    const ended = own('fleet', NOW - 1)
    expect(activeOwn(ended, NOW)).toBeNull()
    expect(hasLockedPlans(ended, NOW)).toBe(false)
  })

  it('место в чужой подписке и отсутствие подписки ничего не закрывают', () => {
    expect(hasLockedPlans(seat, NOW)).toBe(false)
    expect(hasLockedPlans(NO_DEEP, NOW)).toBe(false)
  })

  it('стартовый тариф — текущий; закрытый выбор заменяется им', () => {
    expect(startingPlan(own('pod'), NOW)).toBe('pod')
    expect(startingPlan(NO_DEEP, NOW)).toBe('ping')
    expect(startingPlan(seat, NOW)).toBe('ping')
    expect(allowedPlan('echo', own('pod'), NOW)).toBe('pod')
    expect(allowedPlan('fleet', own('pod'), NOW)).toBe('fleet')
  })
})

describe('строка контекста', () => {
  it('своя подписка — тариф и дата', () => {
    const line = contextLine(own('echo', Date.UTC(2027, 0, 15, 12)), NOW, 'ru', tpl)
    expect(line).toContain('Текущий тариф: Echo')
    expect(line).toContain('Sonar Deep до')
    expect(line).not.toContain('Echo до')
    expect(line).toContain('2027')
  })

  it('место в чужой — про друга', () => {
    expect(contextLine(seat, NOW, 'ru', tpl)).toMatch(/Место в подписке друга до .*2026/)
  })

  it('нет подписки или она кончилась — «Подписки нет»', () => {
    expect(contextLine(NO_DEEP, NOW, 'ru', tpl)).toBe('Подписки нет')
    expect(contextLine(own('ping', NOW - 1), NOW, 'ru', tpl)).toBe('Подписки нет')
  })
})

describe('плашка и кнопка', () => {
  it('«Echo · 1 месяц · 285 ₽» и «Оплатить 285 ₽»', () => {
    const plan = findPlan('echo')
    const period = findPeriod('1m')
    expect(summaryLine(plan, period, '1 месяц')).toBe('Echo · 1 месяц · 285 ₽')
    expect(payLabel('Оплатить {price}', plan, period)).toBe('Оплатить 285 ₽')
  })

  it('за год цена — со скидкой', () => {
    expect(payLabel('Оплатить {price}', findPlan('ping'), findPeriod('12m'))).toBe(`Оплатить ${rub(1350)}`)
  })
})

describe('ошибки заказа', () => {
  it('известные коды сохраняются, остальные — общая', () => {
    expect(orderErrorKey('plan_lower')).toBe('plan_lower')
    expect(orderErrorKey('too_many_orders')).toBe('too_many_orders')
    expect(orderErrorKey('payments_off')).toBe('payments_off')
    expect(orderErrorKey('bad_method')).toBe('bad_method')
    expect(orderErrorKey('agree_required')).toBe('agree_required')
    expect(orderErrorKey('bad_plan')).toBe('bad_plan')
    expect(orderErrorKey('too_expensive')).toBe('too_expensive')
    expect(orderErrorKey('provider_error')).toBe('generic')
    expect(orderErrorKey('')).toBe('generic')
  })
})


it('shows actual current plan, next plan and overall dates separately', () => {
  const end = NOW + 42*DAY
  const current = NOW + 30*DAY
  const status = readDeepStatus({ deep: true, plan: 'echo', until: end, via: 'own',
    plan_ends_at: current, subscription_ends_at: end, next_plan: 'ping', next_plan_starts_at: current })
  const line = contextLine(status, NOW, 'ru', tpl)
  expect(line).toContain('Текущий тариф Echo до')
  expect(line).toContain('Затем Ping с')
  expect(line).toContain('Sonar Deep до')
  expect(status.planUntil).toBe(current)
  expect(status.subscriptionUntil).toBe(end)
  expect(activeOwn(status, NOW)?.until).toBe(end)
  const bad = readDeepStatus({ deep: true, plan: 'echo', until: end, via: 'own',
    plan_ends_at: end + 1, subscription_ends_at: end, next_plan: 'ping', next_plan_starts_at: current })
  expect(contextLine(bad, NOW, 'ru', tpl)).not.toContain('Echo до')
  expect(contextLine(bad, NOW, 'ru', tpl)).not.toContain('Затем Ping')
  expect(contextLine(bad, NOW, 'ru', tpl)).toContain('Sonar Deep активна')
})


it('never shows the owner’s future paid plan for a revocable seat', () => {
  const end = NOW + 42*DAY
  const current = NOW + 30*DAY
  const seat = readDeepStatus({ deep: true, plan: 'echo', until: end, via: 'seat',
    plan_ends_at: current, subscription_ends_at: end, next_plan: 'ping', next_plan_starts_at: current })
  expect(seat.planUntil).toBe(current)
  expect(seat.subscriptionUntil).toBe(current)
  expect(seat.nextPlan).toBeNull()
  expect(seat.nextPlanStart).toBeNull()
  expect(contextLine(seat, NOW, 'ru', tpl)).not.toContain('Затем Ping')
})
