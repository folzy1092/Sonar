// Таблица прав (docs/SONAR_PARALLEL_PLAYER_MIX_DEEP.md «G»): гость / Free / Deep / место / Dev / Dev в тесте Free /
// истёкшая / неверная подпись — при выключенной и включённой оплате, по функциям из `lib/subscription.ts`.
import { describe, expect, it, vi } from 'vitest'
import type { ServerSubscription } from './subscription'

// подпись проверяется своими тестами (subscription-signature.test.ts); здесь «верная» — sig === 'ok'
vi.mock('./subscription-signature', () => ({
  verifiedSubscription: (_id: string, sub: ServerSubscription | null | undefined) =>
    sub && sub.sig === 'ok' ? sub : { deep: false, plan: null, until: null, via: null, limits: true },
}))

const { accessBasis, cacheAdmissionLimit, remotePairLimit, cacheChoiceAllowed, canTestFree, effectiveSubscription, FREE_QUOTAS_LIVE, paymentsOpen, quotasOn } = await import('./access')
const { canCreatePlaylist, canPairRemote, deepLocked, FREE_LIMITS, gatedReverb, gatedSpace, importCap, subscriptionOf } =
  await import('./subscription')

const NOW = 1_800_000_000_000
const srv = (o: Partial<ServerSubscription>): ServerSubscription => ({ deep: false, plan: null, until: null, via: null, limits: false, dev: false, iat: 1, sig: 'ok', ...o })
const me = (sub: ServerSubscription | null) => subscriptionOf({ id: 'u1', subscription: sub }, NOW)

type Role = 'guest' | 'free' | 'deep' | 'seat' | 'dev' | 'dev-test' | 'expired' | 'bad-sig'
function role(r: Role, limits: boolean) {
  switch (r) {
    case 'guest': return { real: subscriptionOf(null, NOW), signedIn: false, test: false }
    case 'free': return { real: me(srv({ limits })), signedIn: true, test: false }
    case 'deep': return { real: me(srv({ deep: true, plan: 'echo', until: NOW + 1e9, via: 'own', limits })), signedIn: true, test: false }
    case 'seat': return { real: me(srv({ deep: true, plan: 'pod', until: NOW + 1e9, via: 'seat', limits })), signedIn: true, test: false }
    case 'dev': return { real: me(srv({ dev: true, limits })), signedIn: true, test: false }
    case 'dev-test': return { real: me(srv({ dev: true, limits })), signedIn: true, test: true }
    case 'expired': return { real: me(srv({ deep: true, plan: 'ping', until: NOW - 1, via: 'own', limits })), signedIn: true, test: false }
    case 'bad-sig': return { real: me(srv({ deep: true, dev: true, limits, sig: 'forged' })), signedIn: true, test: false }
  }
}

/** Что можно по функциям: сведение / реверб / 8D / 6-й плейлист / перенос 2500 / кэш 5 ГБ / 3-й пульт. */
function rights(r: Role, limits: boolean) {
  const { real, signedIn, test } = role(r, limits)
  const sub = effectiveSubscription(real, signedIn, test)
  // пределы плейлистов / переноса / кэша: тест Free — всегда, настоящим Free — только с FREE_QUOTAS_LIVE (решение владельца)
  const quotas = quotasOn(sub, test && canTestFree(real, signedIn))
  return {
    blend: !deepLocked(sub),
    reverb: gatedReverb(true, sub),
    space8: gatedSpace(8, sub) === 8,
    playlist6: canCreatePlaylist(FREE_LIMITS.playlists, sub, quotas),
    import2500: importCap(2500, sub, quotas) === 2500,
    cache5g: cacheChoiceAllowed(5120, sub, test && canTestFree(real, signedIn)),
    remote3: canPairRemote(2, sub),
    basis: accessBasis(real, signedIn, test),
  }
}

const ALL = { blend: true, reverb: true, space8: true, playlist6: true, import2500: true, cache5g: true, remote3: true }
const NONE = { blend: false, reverb: false, space8: false, playlist6: false, import2500: false, cache5g: false, remote3: false }
/** Настоящий Free при включённых пределах: замки Deep есть, а пределы плейлистов / переноса / кэша ждут решения владельца. */
const LOCKED = { ...NONE, playlist6: true, import2500: true, cache5g: true }

describe('таблица прав', () => {
  it('оплата выключена (limits=false): открыто всем, кроме неверной подписи и теста Free', () => {
    expect(rights('guest', false)).toEqual({ ...ALL, basis: 'guest' })
    expect(rights('free', false)).toEqual({ ...ALL, basis: 'payments-off' })
    expect(rights('deep', false)).toEqual({ ...ALL, basis: 'paid' })
    expect(rights('seat', false)).toEqual({ ...ALL, basis: 'seat' })
    expect(rights('dev', false)).toEqual({ ...ALL, basis: 'dev' })
    expect(rights('expired', false)).toEqual({ ...ALL, basis: 'payments-off' })
    // неверная подпись — «Deep нет, пределы включены», даже если сервер отдавал limits=false
    expect(rights('bad-sig', false)).toEqual({ ...LOCKED, basis: 'free' })
    // тест Free включает замки, хотя платежи выключены
    expect(rights('dev-test', false)).toEqual({ ...NONE, basis: 'test-free' })
  })

  it('оплата включена (limits=true): Free и истёкшая закрыты, Deep / место / Dev открыты, Dev в тесте — как Free', () => {
    expect(rights('guest', true)).toEqual({ ...ALL, basis: 'guest' }) // гость не знает о платежах — политика не меняется
    expect(rights('free', true)).toEqual({ ...LOCKED, basis: 'free' })
    expect(rights('deep', true)).toEqual({ ...ALL, basis: 'paid' })
    expect(rights('seat', true)).toEqual({ ...ALL, basis: 'seat' })
    expect(rights('dev', true)).toEqual({ ...ALL, basis: 'dev' })
    expect(rights('expired', true)).toEqual({ ...LOCKED, basis: 'free' })
    expect(rights('bad-sig', true)).toEqual({ ...LOCKED, basis: 'free' })
    expect(rights('dev-test', true)).toEqual({ ...NONE, basis: 'test-free' })
  })

  it('бесплатные пределы в тесте — те же, что у Free: 5-й плейлист можно, 1D·2D звучат, 2 пульта, кэш 2 ГБ', () => {
    const { real } = role('dev-test', false)
    const sub = effectiveSubscription(real, true, true)
    expect(canCreatePlaylist(FREE_LIMITS.playlists - 1, sub, quotasOn(sub, true))).toBe(true)
    expect(gatedSpace(2, sub)).toBe(2)
    expect(canPairRemote(1, sub)).toBe(true)
    expect(cacheChoiceAllowed(FREE_LIMITS.cache_mb, sub, true)).toBe(true)
    expect(importCap(2500, sub, quotasOn(sub, true))).toBe(FREE_LIMITS.import_tracks)
  })

  it('native cache admission and pairing restrictions follow effective rights, not saved settings', () => {
    const dev = role('dev', false).real
    const test = effectiveSubscription(dev, true, true)
    expect(cacheAdmissionLimit(dev, false)).toBeNull()
    expect(remotePairLimit(dev)).toBeNull()
    expect(cacheAdmissionLimit(test, true)).toBe(2048)
    expect(remotePairLimit(test)).toBe(2)
    expect(cacheAdmissionLimit(role('bad-sig', false).real, false)).toBeNull()
    expect(remotePairLimit(role('bad-sig', false).real)).toBe(2)
    expect(cacheAdmissionLimit(role('free', true).real, false)).toBeNull()
  })

  it('пределы для настоящих Free выключены до решения владельца; с флагом — включаются при оплате', () => {
    expect(FREE_QUOTAS_LIVE).toBe(false)
    const free = role('free', true).real
    expect(quotasOn(free, false)).toBe(false)
    expect(quotasOn(free, false, true)).toBe(true)
    expect(quotasOn(role('free', false).real, false, true)).toBe(false)
    expect(quotasOn(role('deep', true).real, false, true)).toBe(false)
    expect(quotasOn(free, true)).toBe(true)
  })

  it('Dev с настоящей Deep в тесте Free тоже ограничен; без теста — Dev', () => {
    const real = me(srv({ deep: true, plan: 'fleet', until: NOW + 1e9, via: 'own', dev: true, limits: true }))
    expect(real.tier).toBe('dev')
    expect(deepLocked(effectiveSubscription(real, true, true))).toBe(true)
    expect(effectiveSubscription(real, true, false)).toBe(real)
    expect(accessBasis(real, true, false)).toBe('dev')
  })
})

describe('кто может включить тест Free', () => {
  it('только вошедший подтверждённый Dev', () => {
    expect(canTestFree(role('dev', false).real, true)).toBe(true)
    expect(canTestFree(role('dev', true).real, true)).toBe(true)
    for (const r of ['guest', 'free', 'deep', 'seat', 'expired', 'bad-sig'] as const) expect(canTestFree(role(r, true).real, r !== 'guest')).toBe(false)
    // ник «folzy» без входа — значок у чужого профиля, не право тестировать
    expect(canTestFree(subscriptionOf({ username: 'folzy' }), false)).toBe(false)
  })

  it('флаг теста у не-Dev ничего не меняет', () => {
    for (const r of ['free', 'deep', 'seat', 'bad-sig'] as const) {
      const { real } = role(r, false)
      expect(effectiveSubscription(real, true, true)).toBe(real)
      expect(accessBasis(real, true, true)).not.toBe('test-free')
    }
  })
})

describe('покупку предлагать', () => {
  it('только когда оплата включена; без входа — не прячем', () => {
    expect(paymentsOpen(role('free', true).real, true)).toBe(true)
    expect(paymentsOpen(role('free', false).real, true)).toBe(false)
    expect(paymentsOpen(role('dev', false).real, true)).toBe(false)
    expect(paymentsOpen(role('guest', false).real, false)).toBe(true)
  })
})
