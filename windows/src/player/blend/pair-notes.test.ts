// Проверяем реальный отпечаток профиля, локальную запись и повторное открытие, без нативного API.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { accountScopeChanged } from '../../lib/library-scope'
import { privateSession } from '../../lib/private-session.svelte'
import type { BlendAnalysis } from './analysis'
import { ISSUES } from './pair-feedback'

const scope = vi.hoisted(() => ({
  account: { user: { id: 'test-account' }, signedIn: true, server: 'https://studio.invalid' },
  stamp: 'stamp' as string | undefined,
  loaded: true,
}))
vi.mock('../../lib/account.svelte', () => ({ account: scope.account }))
vi.mock('../../lib/settings.svelte', () => ({
  settings: { get loaded() { return scope.loaded }, verifiedProfileStamp: () => scope.stamp },
}))
import { pairNotes } from './pair-notes.svelte'

const store = new Map<string, string>()
const storage = {
  setItem: vi.fn((key: string, value: string) => { store.set(key, value) }),
  getItem: vi.fn((key: string) => store.get(key) ?? null),
  removeItem: vi.fn((key: string) => { store.delete(key) }),
}
const a = { ref: 'sc:song-123', version: 1, bars: { low: [0.5] } } as BlendAnalysis
const b = { ref: 'ym:song-456', version: 1, bars: { low: [0.1] } } as BlendAnalysis
const plan = { outMs: 11_025, inMs: 31 }
function owner(id: string) {
  accountScopeChanged(true)
  scope.account.user.id = id
  scope.stamp = 'generation-' + id
}

describe('F07 • уточнения принадлежат паре, аккаунту и версии анализа', () => {
  beforeEach(() => {
    vi.stubGlobal('localStorage', storage)
    vi.clearAllMocks()
    store.clear()
    owner('test-account')
    scope.account.signedIn = scope.loaded = true
    scope.account.server = 'https://studio.invalid'
  })
  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it('пять причин можно сменить и снять, сохраняются только отпечатки, причина и две позиции', async () => {
    const bound = (await pairNotes.bind(a, b))!
    for (const reason of ISSUES) {
      expect(pairNotes.save(bound, plan, reason)).toBe(true)
      expect(pairNotes.count).toBe(1)
      expect(pairNotes.note(bound)).toEqual({ ...plan, reason })
      const [[key, value]] = [...store]
      expect(key).toMatch(/^sonar\.blend-notes\.v1\.[a-f0-9]{64}$/)
      expect(JSON.parse(value)).toEqual([[expect.stringMatching(/^[a-f0-9]{64}$/), reason, plan.outMs, plan.inMs]])
      expect(value + key).not.toMatch(/test-account|studio|song-|generation-/)
    }
    expect(pairNotes.save(bound, plan, null)).toBe(true)
    expect(store.size).toBe(0)
    expect(pairNotes.count).toBe(0)
  })

  it('новая сессия читает запись, изменение полей или порядка треков исключает её', async () => {
    pairNotes.save((await pairNotes.bind(a, b))!, plan, 'tempo')
    accountScopeChanged(false)
    expect((await pairNotes.bind(Object.assign({ bars: a.bars }, a), b))?.note?.reason).toBe('tempo')
    expect((await pairNotes.bind(b, a))?.note).toBeUndefined()
    expect((await pairNotes.bind({ ...a, version: 2 }, b))?.note).toBeUndefined()
    expect((await pairNotes.bind(a, { ...b, bars: { ...b.bars, low: [0.11] } }))?.note).toBeUndefined()
    expect((await pairNotes.bind(a, { ...b, ref: 'sc:3' }))?.note).toBeUndefined()
  })

  it('A → B → A и другой сервер не принимают запись или очистку из старой карточки', async () => {
    const original = (await pairNotes.bind(a, b))!
    const shelf = pairNotes.active!
    pairNotes.save(original, plan, 'voice')
    owner('another')
    const next = (await pairNotes.bind(a, b))!
    expect(next.note).toBeUndefined()
    pairNotes.save(next, plan, 'bass')
    expect(pairNotes.save(original, plan, 'entry')).toBe(false)
    owner('test-account')
    expect((await pairNotes.bind(a, b))?.note?.reason).toBe('voice')
    expect(pairNotes.clear(shelf)).toBe(false)
    expect(pairNotes.save(original, plan, null)).toBe(false)
    scope.account.server = 'https://other.invalid'
    expect((await pairNotes.bind(a, b))?.note).toBeUndefined()
    scope.account.server = 'https://studio.invalid'
    await pairNotes.open()
    expect(pairNotes.clear(pairNotes.active!)).toBe(true)
    owner('another')
    expect((await pairNotes.bind(a, b))?.note?.reason).toBe('bass')
    expect(store.size).toBe(1)
  })

  it('без подтверждения, до загрузки и в приватном режиме нет даже чтения', async () => {
    scope.account.signedIn = false
    expect(await pairNotes.bind(a, b)).toBeUndefined()
    scope.account.signedIn = true
    scope.loaded = false
    expect(await pairNotes.bind(a, b)).toBeUndefined()
    scope.loaded = true
    scope.stamp = undefined
    expect(await pairNotes.bind(a, b)).toBeUndefined()
    scope.stamp = 'ok'
    privateSession.set(true)
    expect(await pairNotes.bind(a, b)).toBeUndefined()
    expect(storage.getItem).not.toHaveBeenCalled()
    privateSession.set(false)
    const old = (await pairNotes.bind(a, b))!
    privateSession.set(true)
    privateSession.set(false)
    expect(pairNotes.save(old, plan, 'bass')).toBe(false)
    expect(store.size).toBe(0)
  })

  it('результат расчёта, пришедший после A → B → A, не получает права на запись', async () => {
    await pairNotes.open()
    const started = pairNotes.bind(a, b)
    await Promise.resolve()
    owner('another')
    owner('test-account')
    expect(await started).toBeUndefined()
  })

  it('при недоступном хранилище и ошибке записи нет мнимого успеха', async () => {
    storage.getItem.mockImplementationOnce(() => { throw new Error('unavailable') })
    expect(await pairNotes.bind(a, b)).toBeUndefined()
    const bound = (await pairNotes.bind(a, b))!
    storage.setItem.mockImplementationOnce(() => { throw new Error('quota') })
    expect(pairNotes.save(bound, plan, 'voice')).toBe(false)
    expect(pairNotes.note(bound)).toBeUndefined()
    expect(pairNotes.save(bound, { ...plan, inMs: NaN }, 'voice')).toBe(false)
    expect(pairNotes.save(bound, plan, 'not-supported' as never)).toBe(false)
    expect(pairNotes.count).toBe(0)
  })

  it('не доверяет повреждённым данным и ограничивает объём последних записей', async () => {
    const bound = (await pairNotes.bind(a, b))!
    const shelf = pairNotes.active!
    store.set(shelf.key, JSON.stringify([[bound.key, 'unknown', 1, 0], [bound.key, 'bass', -1, 0], null]))
    accountScopeChanged(false)
    expect((await pairNotes.bind(a, b))?.note).toBeUndefined()
    expect(pairNotes.count).toBe(0)
    store.set(shelf.key, JSON.stringify(Array.from({ length: 256 }, (_, i) =>
      [i.toString(16).padStart(64, '0'), 'entry', 100, 20])))
    expect(pairNotes.save((await pairNotes.bind(a, b))!, plan, 'length')).toBe(true)
    expect(pairNotes.count).toBe(256)
    expect(JSON.parse(store.get(shelf.key)!)[0][0]).toBe('1'.padStart(64, '0'))
  })
})
