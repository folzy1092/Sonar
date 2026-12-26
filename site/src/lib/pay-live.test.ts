import { afterEach, describe, expect, test, vi } from 'vitest'
import { PAYMENTS_OFF, POLL_TRIES, orderBody, orderFromQuery, pickUsername, pollOrder, readOrder, readPayments } from './pay-live'

const order = 'p_abcdefghijklmnopqrstuv'
const now = Date.UTC(2026, 11, 25)
const receipt = { id: order, status: 'paid', username: 'bob', deep_until: now + 1 }

describe('pollOrder', () => {
  afterEach(() => vi.useRealTimers())

  test('keeps waiting after a network failure and returns a later payment', async () => {
    vi.useFakeTimers()
    const paid = readOrder(receipt, order, now)
    const read = vi.fn().mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce(paid)
    const result = pollOrder(read)
    await vi.runAllTimersAsync()
    expect(await result).toEqual(paid)
    expect(read).toHaveBeenCalledTimes(2)
  })

  test('returns the last pending result even when the final request fails', async () => {
    vi.useFakeTimers()
    const pending = readOrder({ id: order, status: 'pending' }, order)
    let calls = 0
    const read = async () => {
      if (++calls === POLL_TRIES) throw new Error('offline')
      return pending
    }
    const result = pollOrder(read)
    await vi.runAllTimersAsync()
    expect(await result).toEqual(pending)
    expect(calls).toBe(POLL_TRIES)
  })

  test('returns the unavailable result after all requests fail', async () => {
    vi.useFakeTimers()
    const read = vi.fn().mockResolvedValue(null)
    const result = pollOrder(read)
    await vi.runAllTimersAsync()
    expect(await result).toBeNull()
    expect(read).toHaveBeenCalledTimes(POLL_TRIES)
  })
})

describe('pay-live', () => {
  test('ник на /pay: адрес важнее cookie, иначе cookie, иначе пусто', () => {
    expect(pickUsername('?u=Alice', 'a=1; sonar_who=bob')).toBe('alice')
    expect(pickUsername('?u=@alice', 'sonar_who=bob')).toBe('alice')
    expect(pickUsername('?plan=pro', 'a=1; sonar_who=bob_2')).toBe('bob_2')
    expect(pickUsername('', 'sonar_who=bob')).toBe('bob')
    expect(pickUsername('?plan=pro', '')).toBe('')
    expect(pickUsername('', 'a=1; b=2')).toBe('')
  })

  test('кривой ник в cookie или адресе не подставляется', () => {
    expect(pickUsername('', 'sonar_who=<script>')).toBe('')
    expect(pickUsername('', 'sonar_who=%E0%A4%A')).toBe('')
    expect(pickUsername('?u=!!', 'sonar_who=<script>')).toBe('')
    expect(pickUsername('?u=!!', 'sonar_who=bob')).toBe('bob')
    expect(pickUsername('?u=ab', 'sonar_who=bob')).toBe('bob')
  })

  test('оплата выключена, если сервер молчит или блок кривой', () => {
    expect(readPayments(null)).toEqual(PAYMENTS_OFF)
    expect(readPayments({})).toEqual(PAYMENTS_OFF)
    expect(readPayments({ payments: { enabled: 'yes', methods: [] } })).toEqual(PAYMENTS_OFF)
  })

  test('остались только карточные способы — оплата для сайта выключена', () => {
    expect(
      readPayments({ payments: { enabled: true, methods: [{ id: 11, key: 'card' }, { id: 12, key: 'intl_card' }] } }),
    ).toEqual(PAYMENTS_OFF)
  })

  test('неизвестные и карточные способы отбрасываются', () => {
    const live = readPayments({
      payments: {
        enabled: true,
        methods: [{ id: 2, key: 'sbp' }, { id: 99, key: 'other' }, { id: 'x', key: 'crypto' }, { id: 3, key: 'card' }, { id: 4, key: 'intl_card' }, { id: 5, key: 'sberpay' }, { id: 6, key: 'erip' }, { id: 7, key: 'crypto' }],
      },
    })
    expect(live).toEqual({ enabled: true, methods: [{ id: 2, key: 'sbp' }, { id: 7, key: 'crypto' }] })
  })

  test('результат относится только к заказу из ссылки', () => {
    expect(readOrder(receipt, order, now)).toEqual({ state: 'paid', username: 'bob', until: now + 1 })
    for (const id of [undefined, 'p_anotherorder12345']) {
      expect(readOrder({ ...receipt, id }, order, now)).toEqual({ state: 'unknown' })
    }
  })

  test('квитанция без действующего срока и получателя не подтверждает активный Deep', () => {
    for (const deep_until of [null, undefined, now, now - 1, Infinity, 9e15, String(now + 1)]) {
      expect(readOrder({ ...receipt, deep_until }, order, now)).toEqual({ state: 'receipt' })
    }
    expect(readOrder({ ...receipt, username: null }, order, now)).toEqual({ state: 'receipt' })
  })

  test('спор, возврат и ошибки не подтверждают право на Deep даже с датой', () => {
    for (const [status, state] of Object.entries({
      created: 'pending', pending: 'pending', canceled: 'failed', failed: 'failed', disputed: 'disputed',
      refunded: 'returned', chargeback: 'returned', mismatch: 'support', weird: 'pending', constructor: 'pending',
    })) {
      expect(readOrder({ ...receipt, status }, order, now)).toEqual({ state })
    }
    expect(readOrder({}, order)).toBeNull()
  })

  test('номер заказа — только похожий на серверный', () => {
    expect(orderFromQuery('?order=p_abcdefghijklmnopqrstuv')).toBe('p_abcdefghijklmnopqrstuv')
    expect(orderFromQuery('?order=<script>')).toBe('')
    expect(orderFromQuery('?plan=ping')).toBe('')
  })

  test('тело заказа всегда с согласием, числовым способом и без суммы', () => {
    const body = JSON.parse(orderBody({ username: 'bob', plan: 'echo', period: '3m', method: 7, lang: 'en' }))
    expect(body).toEqual({ username: 'bob', plan: 'echo', period: '3m', method: 7, lang: 'en', agree: true })
  })
})
