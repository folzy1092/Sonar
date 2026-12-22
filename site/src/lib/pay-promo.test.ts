import { describe, expect, test } from 'vitest'
import { ownPromo, promoBody, promosEnabled, PromoPreview, readPromoQuote } from './pay-promo'
import { orderBody } from './pay-live'

const raw = { list_amount: 150, amount: 125, discount: 25, currency: 'RUB' } as const
const req = { username: 'bob', plan: 'ping', period: '1m', method: 2, lang: 'en' }

describe('pay promo', () => {
  test('feature off unless explicit flag; same verified username only', () => {
    expect(promosEnabled({ promotions_enabled: true })).toBe(true)
    for (const config of [null, {}, { promotions_enabled: 'true' }]) expect(promosEnabled(config)).toBe(false)
    expect(ownPromo('BOB', 'bob')).toBe(true)
    expect(ownPromo('alice', 'bob')).toBe(false)
    expect(ownPromo('bob', null)).toBe(false)
    expect(ownPromo('', '')).toBe(false)
  })
  test('strict price breakdown in integer rubles; no malformed, zero, free or inconsistent quotes', () => {
    expect(readPromoQuote(raw)).toEqual(raw)
    const recovered = { ...raw, request_id: '650556e5-ce44-4f90-b2d0-429c35657a99' }
    expect(readPromoQuote(recovered)).toEqual(recovered)
    expect(readPromoQuote({ ...raw, request_id: 'invalid' })).toBeNull()
    for (const bad of [null, { ...raw, amount: 0 }, { ...raw, amount: 125.5 }, { ...raw, discount: 24 },
      { ...raw, discount: 0 }, { ...raw, currency: 'USD' }, { ...raw, list_amount: '150' }]) {
      expect(readPromoQuote(bad)).toBeNull()
    }
  })
  test('quote body and authenticated order body are separate from regular purchase', () => {
    expect(JSON.parse(promoBody(req, 'CODE'))).toEqual({ ...req, promo_code: 'CODE' })
    expect(JSON.parse(promoBody(req, 'CODE', raw))).toEqual({ ...req, promo_code: 'CODE', agree: true, expected_amount: 125 })
    expect(JSON.parse(orderBody(req))).toEqual({ ...req, agree: true })
  })
  test('accept preview only for its generation; A → B → A and clear invalidate', () => {
    const state = new PromoPreview()
    state.update('A')
    const old = state.begin()
    state.update('B')
    state.update('A')
    const next = state.begin()
    expect(state.finish(old, raw)).toBe(false)
    expect(state.pending).toBe(true)
    expect(state.finish(next, raw)).toBe(true)
    expect(state.quote).toEqual(raw)
    state.update('A')
    expect(state.quote).toEqual(raw)
    state.invalidate()
    expect(state.quote).toBeNull()
    expect(state.finish(next, raw)).toBe(false)
  })
})
