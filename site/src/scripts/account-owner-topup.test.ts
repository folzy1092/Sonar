import { describe, expect, it } from 'vitest'
import { checkoutUrl, parseTopupAmount, readOwnerTopup } from './account-owner-topup'

describe('owner test topup profile', () => {
  it('only shows an explicitly enabled, correctly shaped result', () => {
    expect(readOwnerTopup({ enabled: true, balance: 42, amount: 42, order_id: 'p_id', status: 'paid' }))
      .toEqual({ balance: 42, amount: 42, order: 'p_id', status: 'paid', canStart: false })
    expect(readOwnerTopup({ enabled: false, balance: 10, order_id: null, status: null })).toBe(null)
    expect(readOwnerTopup({ enabled: true, balance: '10', order_id: null, status: null })).toBe(null)
  })
  it('does not invent an invoice amount for a legacy response', () => {
    expect(readOwnerTopup({ enabled: true, balance: 0, order_id: 'p_old', status: 'test_reviewed', can_start: true }))
      .toEqual({ balance: 0, amount: null, order: 'p_old', status: 'test_reviewed', canStart: true })
  })
  it('accepts only HTTPS checkout URLs without credentials', () => {
    expect(checkoutUrl({ url: 'https://pay.platega.io/id' })).toBe('https://pay.platega.io/id')
    for (const url of ['/account', 'javascript:alert(1)', 'http://pay.platega.io/id', 'https://host@pay.platega.io/id']) {
      expect(checkoutUrl({ url })).toBe(null)
    }
  })
  it.each(['10', '99', '1000'])('keeps the exact whole-ruble amount %s', value => {
    expect(parseTopupAmount(value)).toBe(Number(value))
  })
  it.each(['9', '0', '-10', '10.10', '10,10', '1e2', '+10', '1001', '999999999', '', ' 10', '010'])('rejects %j', value => {
    expect(parseTopupAmount(value)).toBe(null)
  })
})
