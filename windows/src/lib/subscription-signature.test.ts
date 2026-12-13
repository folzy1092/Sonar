import { describe, expect, it } from 'vitest'
import { sha512, subscriptionMessage, subscriptionSigned, verifiedSubscription } from './subscription-signature'
import { subscriptionOf, type ServerSubscription } from './subscription'

// Вектор сгенерирован `server/sonar/subsign.py` (seed 32×0x07): тот же в тестах iPhone и Android.
const KEY = '6kpsY-KcUgq-9VB7Ey7F-ZVHdq6-vnuSQh7qaRRG0iw'
const IAT = 1_796_000_000_123
const signed: ServerSubscription = {
  deep: true, plan: 'echo', until: 1_796_000_000_000, via: 'own', limits: true, dev: false, iat: IAT,
  sig: 'MkzCe3U7v4SbIhxIuk-4wPw4Wes3p2xUY_fm5nfbes156JomYn9kXsWv7JFQ20YhhKIr8zUt2xOL4jxQfwDGCQ',
}
const dev: ServerSubscription = {
  deep: false, plan: null, until: null, via: null, limits: true, dev: true, iat: IAT,
  sig: '4nUM3RUqhy_vx6j5Cu_aCuRBWmqnI2yiFD0wBDm3D2LWPAqeXKiS2hjKFN5CfURIny2BvcXyxXVrhTqKlDRJBQ',
}

describe('подпись подписки', () => {
  it('sha512 — известные ответы', () => {
    const hex = (b: Uint8Array) => [...b].map((x) => x.toString(16).padStart(2, '0')).join('')
    expect(hex(sha512(new TextEncoder().encode('abc')))).toBe(
      'ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f',
    )
  })

  it('строка как на сервере', () => {
    expect(subscriptionMessage('u1', signed)).toBe('sonar-sub1|u1|1|echo|1796000000000|own|1|0|1796000000123')
  })

  it('верная подпись принимается, правка и чужой id — нет', () => {
    expect(subscriptionSigned('u1', signed, KEY)).toBe(true)
    expect(subscriptionSigned('u2', signed, KEY)).toBe(false)
    expect(subscriptionSigned('u1', { ...signed, until: 59_000_000_000_000 }, KEY)).toBe(false)
    expect(subscriptionSigned('u1', { ...signed, dev: true }, KEY)).toBe(false)
    expect(subscriptionSigned('u1', { ...signed, limits: false }, KEY)).toBe(false)
    expect(subscriptionSigned('u1', { ...signed, sig: undefined }, KEY)).toBe(false)
    expect(subscriptionSigned('u1', null, KEY)).toBe(false)
  })

  it('без верной подписи Deep закрыт, пределы включены', () => {
    const bad = verifiedSubscription('u1', { ...signed, plan: 'fleet' }, KEY)
    expect(bad).toMatchObject({ deep: false, limits: true })
    expect(verifiedSubscription('u1', undefined, KEY)).toMatchObject({ deep: false, limits: true })
    expect(verifiedSubscription('u1', signed, KEY)).toBe(signed)
  })

  it('Dev — только флаг сервера; ник у вошедшего ничего не даёт', () => {
    expect(subscriptionOf({ username: 'folzy' }).tier).toBe('dev') // чужой профиль, значок по нику
    expect(subscriptionOf({ id: 'u9', username: 'folzy', subscription: null }).tier).toBe('free')
  })
})
