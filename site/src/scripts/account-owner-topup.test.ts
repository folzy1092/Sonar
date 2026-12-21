import { describe, expect, it } from 'vitest'
import { checkoutUrl, readOwnerTopup } from './account-owner-topup'
describe('owner test topup profile', () => {
  it('only shows an explicitly enabled, correctly shaped result', () => {
    expect(readOwnerTopup({ enabled: true, balance: 10, order_id: 'p_id', status: 'paid' }))
      .toEqual({ balance: 10, order: 'p_id', status: 'paid' })
    expect(readOwnerTopup({ enabled: false, balance: 10, order_id: null, status: null })).toBe(null)
    expect(readOwnerTopup({ enabled: true, balance: '10', order_id: null, status: null })).toBe(null)
  })
  it('accepts only HTTPS checkout URLs without credentials', () => {
    expect(checkoutUrl({ url: 'https://pay.platega.io/id' })).toBe('https://pay.platega.io/id')
    for (const url of ['/account', 'javascript:alert(1)', 'http://pay.platega.io/id', 'https://host@pay.platega.io/id']) {
      expect(checkoutUrl({ url })).toBe(null)
    }
  })
})
