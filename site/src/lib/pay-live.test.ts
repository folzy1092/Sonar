import { afterEach, describe, expect, test, vi } from 'vitest'
import { PAYMENTS_OFF, POLL_TRIES, orderBody, orderFromQuery, pickUsername, isFinalReceipt, pollOrder, readOrder, readPayments } from './pay-live'

const ORDER = 'p_abcdefghijklmnopqrstuv'
const NOW = 1700000000000
const UNTIL = NOW + 100000
const parseReceipt = (o: Record<string, unknown>, now = NOW) => readOrder({ id: ORDER, ...o }, ORDER, now)

describe('pollOrder', () => {
  afterEach(() => vi.useRealTimers())

  test('keeps waiting after a network failure and returns a later payment', async () => {
    vi.useFakeTimers()
    const paid = parseReceipt({ status: 'paid', username: 'bob', deep_until: UNTIL })
    const read = vi.fn().mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce(paid)
    const result = pollOrder(read)
    await vi.runAllTimersAsync()
    expect(await result).toEqual(paid)
    expect(read).toHaveBeenCalledTimes(2)
  })

  test('returns the last pending result even when the final request fails', async () => {
    vi.useFakeTimers()
    const pending = parseReceipt({ status: 'pending' })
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

  test('заказ не подтверждает существование активной подписки без актуального срока', () => {
    expect(parseReceipt({ status: 'paid', username: 'bob', deep_until: UNTIL })).toEqual({ state: 'paid', username: 'bob', until: UNTIL })
    for (const until of [null, NOW, NOW-1, Number.NaN, Number.MAX_SAFE_INTEGER, 'future']) {
      expect(parseReceipt({ status: 'paid', username: 'bob', deep_until: until })).toEqual({ state: 'receipt' })
    }
    expect(parseReceipt({ status: 'paid', username: '<script>', deep_until: UNTIL })).toEqual({ state: 'receipt' })
    expect(parseReceipt({ status: 'paid', username: 'bob', deep_until: UNTIL, id: 'foreign' })).toEqual({ state: 'unknown' })
    expect(readOrder({ status: 'paid' }, ORDER)).toEqual({ state: 'unknown' })
    expect(readOrder({}, ORDER)).toBeNull()
  })
  test('спор не становится успешной оплатой и не снимает ограничение повторной попытки', () => {
    for (const [status,state] of [['canceled','failed'], ['pending','pending'], ['disputed','disputed'], ['refunded','returned'], ['chargeback','returned'], ['mismatch','support'], ['weird','pending']]) {
      expect(parseReceipt({ status })?.state).toBe(state)
    }
    expect(isFinalReceipt({ state: 'disputed' })).toBe(false)
    expect(isFinalReceipt({ state: 'unknown' })).toBe(false)
    expect(isFinalReceipt({ state: 'login' })).toBe(false)
    expect(isFinalReceipt({ state: 'support' })).toBe(false)
    expect(isFinalReceipt({ state: 'receipt' })).toBe(true)
    expect(isFinalReceipt({ state: 'returned' })).toBe(true)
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
