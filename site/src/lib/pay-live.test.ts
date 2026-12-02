import { describe, expect, test } from 'vitest'
import { PAYMENTS_OFF, orderBody, orderFromQuery, readOrder, readPayments } from './pay-live'

describe('pay-live', () => {
  test('оплата выключена, если сервер молчит или блок кривой', () => {
    expect(readPayments(null)).toEqual(PAYMENTS_OFF)
    expect(readPayments({})).toEqual(PAYMENTS_OFF)
    expect(readPayments({ payments: { enabled: 'yes', methods: [] } })).toEqual(PAYMENTS_OFF)
  })

  test('неизвестные способы отбрасываются', () => {
    const live = readPayments({ payments: { enabled: true, methods: [{ id: 2, key: 'sbp' }, { id: 99, key: 'other' }, { id: 'x', key: 'card' }] } })
    expect(live).toEqual({ enabled: true, methods: [{ id: 2, key: 'sbp' }] })
  })

  test('статус заказа сводится к трём состояниям', () => {
    expect(readOrder({ status: 'paid', username: 'bob', deep_until: 5 })).toEqual({ state: 'paid', username: 'bob', until: 5 })
    expect(readOrder({ status: 'canceled' })?.state).toBe('failed')
    expect(readOrder({ status: 'pending' })?.state).toBe('pending')
    expect(readOrder({ status: 'disputed' })?.state).toBe('paid')
    expect(readOrder({ status: 'refunded' })?.state).toBe('returned')
    expect(readOrder({ status: 'chargeback' })?.state).toBe('returned')
    expect(readOrder({ status: 'mismatch' })?.state).toBe('support')
    expect(readOrder({ status: 'weird' })?.state).toBe('pending')
    expect(readOrder({})).toBeNull()
  })

  test('номер заказа — только похожий на серверный', () => {
    expect(orderFromQuery('?order=p_abcdefghijklmnopqrstuv')).toBe('p_abcdefghijklmnopqrstuv')
    expect(orderFromQuery('?order=<script>')).toBe('')
    expect(orderFromQuery('?plan=ping')).toBe('')
  })

  test('тело заказа всегда с согласием и без суммы', () => {
    const body = JSON.parse(orderBody({ username: 'bob', plan: 'echo', period: '3m', method: null, lang: 'en' }))
    expect(body).toEqual({ username: 'bob', plan: 'echo', period: '3m', method: null, lang: 'en', agree: true })
  })
})
