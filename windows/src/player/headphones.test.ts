import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { biquadType, curvePath, filterDb, logFreqs, parseProfile, responseDb, type HeadphoneProfile } from './headphones'

const fixture = JSON.parse(readFileSync(new URL('./headphones.fixture.json', import.meta.url), 'utf8')) as {
  sample_rate: number
  profile: HeadphoneProfile
  freqs: number[]
  expected_db: number[]
}

describe('коррекция наушников', () => {
  it('отклик на общем примере ПК и iPhone', () => {
    const got = responseDb(fixture.profile, fixture.freqs, fixture.sample_rate)
    got.forEach((db, i) => expect(db).toBeCloseTo(fixture.expected_db[i], 2))
  })
  it('пик на своей частоте даёт своё усиление, полка — далеко от частоты', () => {
    expect(filterDb({ type: 'PK', fc: 1000, q: 1, gain_db: 6 }, 1000, 48000)).toBeCloseTo(6, 3)
    expect(filterDb({ type: 'PK', fc: 1000, q: 1, gain_db: 6 }, 20, 48000)).toBeCloseTo(0, 1)
    expect(filterDb({ type: 'LSC', fc: 105, q: 0.7, gain_db: 6 }, 20, 48000)).toBeCloseTo(6, 0)
    expect(filterDb({ type: 'HSC', fc: 10000, q: 0.7, gain_db: -3 }, 20000, 48000)).toBeCloseTo(-3, 0)
  })
  it('предусиление сдвигает всю кривую', () => {
    const flat = responseDb({ preamp_db: -4, filters: [{ type: 'PK', fc: 1000, q: 1, gain_db: 0 }] }, [100, 10000])
    flat.forEach((x) => expect(x).toBeCloseTo(-4, 6))
  })
  it('типы фильтров — как у BiquadFilterNode', () => {
    expect([biquadType('PK'), biquadType('LSC'), biquadType('HSC')]).toEqual(['peaking', 'lowshelf', 'highshelf'])
  })
  it('ответ сервера проверяется: кривые числа и пустые фильтры — мимо', () => {
    expect(parseProfile(fixture.profile)?.filters).toHaveLength(10)
    expect(parseProfile({ ...fixture.profile, form: 1 })?.form).toBeUndefined()
    expect(parseProfile({ ...fixture.profile, filters: [] })).toBeNull()
    expect(parseProfile({ ...fixture.profile, preamp_db: -90 })).toBeNull()
    expect(parseProfile({ ...fixture.profile, filters: [{ type: 'BP', fc: 100, q: 1, gain_db: 1 }] })).toBeNull()
    expect(parseProfile({ ...fixture.profile, filters: [{ type: 'PK', fc: 5, q: 1, gain_db: 1 }] })).toBeNull()
    expect(parseProfile(null)).toBeNull()
    expect(parseProfile('строка')).toBeNull()
  })
  it('ось и путь графика', () => {
    const f = logFreqs(4, 20, 20000)
    expect(f[0]).toBeCloseTo(20)
    expect(f[3]).toBeCloseTo(20000)
    expect(f[1]).toBeCloseTo(200)
    expect(curvePath([0, 12, -24], 100, 40)).toBe('M0.0 20.0 L50.0 0.0 L100.0 40.0')
    expect(curvePath([], 100, 40)).toBe('')
  })
})
