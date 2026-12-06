import { describe, expect, it } from 'vitest'
import { deepBadgeText } from './profile-badges'
import { subscriptionOf, type ServerSubscription } from './subscription'

const own = (over: Partial<ServerSubscription>): ServerSubscription => ({ deep: true, plan: 'fleet', until: null, via: 'own', ...over })

describe('deepBadgeText: значок подписки у имени', () => {
  it('разработчик без настоящей подписки: значка нет (Dev — не подписка)', () => {
    expect(deepBadgeText(subscriptionOf({ username: 'folzy' }))).toBeNull()
    expect(deepBadgeText(subscriptionOf({ username: '@Folzy' }))).toBeNull()
  })

  it('разработчик с настоящей подпиской: тариф (подписка считается без ника)', () => {
    expect(deepBadgeText(subscriptionOf({ subscription: own({ plan: 'echo' }) }))).toBe('Echo')
  })

  it('своя подписка: название тарифа', () => {
    expect(deepBadgeText(subscriptionOf({ username: 'anna', subscription: own({ plan: 'fleet' }) }))).toBe('Fleet')
    expect(deepBadgeText(subscriptionOf({ username: 'anna', subscription: own({ plan: 'ping' }) }))).toBe('Ping')
    expect(deepBadgeText(subscriptionOf({ username: 'anna', subscription: own({ plan: 'pod' }) }))).toBe('Pod')
  })

  it('место в чужой подписке: «Deep»', () => {
    expect(deepBadgeText(subscriptionOf({ username: 'anna', subscription: own({ plan: 'fleet', via: 'seat' }) }))).toBe('Deep')
  })

  it('тариф неизвестен: «Deep»', () => {
    expect(deepBadgeText(subscriptionOf({ username: 'anna', subscription: own({ plan: null }) }))).toBe('Deep')
  })

  it('бесплатный Sonar или срок вышел: значка нет', () => {
    expect(deepBadgeText(subscriptionOf({ username: 'anna' }))).toBeNull()
    expect(deepBadgeText(subscriptionOf({ username: 'anna', subscription: own({ until: 1 }) }))).toBeNull()
  })

  it('друг: «Deep» только если сервер прислал deep', () => {
    expect(deepBadgeText(null, true)).toBe('Deep')
    expect(deepBadgeText(null, false)).toBeNull()
    expect(deepBadgeText(null)).toBeNull()
  })
})
