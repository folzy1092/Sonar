import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { SONAR_TRANSPORT, SONAR_SERVER_ERROR, SONAR_REQUEST_FAILED, SONAR_TLS } from './sonar-connection'
const io = vi.hoisted(() => ({ invoke: vi.fn() }))
vi.mock('@tauri-apps/api/core', () => ({ invoke: io.invoke }))
vi.mock('@tauri-apps/api/event', () => ({ listen: async () => () => {} }))
vi.mock('./tauri', () => ({ isTauri: true }))
const { account } = await import('./account.svelte')
const { offline } = await import('./offline.svelte')
beforeEach(() => { offline.on = false; io.invoke.mockReset() })
afterEach(() => vi.unstubAllGlobals())

it.each([
  [SONAR_TRANSPORT, true, SONAR_TRANSPORT],
  [SONAR_TRANSPORT, false, 'Нет сети'],
  [SONAR_SERVER_ERROR, false, SONAR_SERVER_ERROR],
  [SONAR_TLS, true, SONAR_TLS],
  [new Error('unsafe internal text'), true, SONAR_REQUEST_FAILED],
  ['Слишком много попыток — подожди немного', true, 'Слишком много попыток — подожди немного'],
])('classifies the account startup probe without losing the saved session: %s (%s)', async (error, onLine, expected) => {
  vi.stubGlobal('navigator', { onLine })
  io.invoke.mockImplementation(async (op: string) => {
    if (op === 'account_status') return { server: 'local', signed_in: true, user: { id: 'test' } }
    if (op !== 'account_ping' && op !== 'sonar_connection_check') throw new Error('unexpected call')
    throw error
  })
  await account.init()
  expect(account.checked).toBe(true)
  expect(account.signedIn).toBe(true)
  expect(account.reachable).toBe(false)
  expect(account.connectionIssue).toBe(expected)
})
it('keeps intentional offline distinct, then discards a late failure after a successful retry', async () => {
  offline.on = true
  io.invoke.mockResolvedValueOnce(false)
  await account.ping()
  expect(account.connectionIssue).toBe('Офлайн-режим')
  offline.on = false
  let reject!: (e: unknown) => void
  io.invoke.mockImplementationOnce(() => new Promise((_res, rej) => { reject = rej })).mockResolvedValueOnce(true)
  const before = account.ping()
  await account.ping()
  reject(SONAR_TRANSPORT)
  await before
  expect(account.reachable).toBe(true)
})

it('a failed social request returns immediately, then gets a route hint without replaying it', async () => {
  const { serverApi } = await import('./server-api')
  const { shownSonarFailure } = await import('./sonar-route.svelte')
  const { ROUTE_RU } = await import('./sonar-connection')
  account.server = 'https://sonar.invalid/api'
  let fail!: (e: unknown) => void
  io.invoke.mockImplementation((op) => {
    if (op === 'sonar_connection_check') return new Promise((_res, reject) => { fail = reject })
    if (op === 'account_api') return Promise.reject(SONAR_TRANSPORT)
    return Promise.reject('unexpected')
  })
  await expect(serverApi('POST', 'friends/add', {})).rejects.toBe(SONAR_TRANSPORT)
  await expect(serverApi('GET', 'friends')).rejects.toBe(SONAR_TRANSPORT)
  expect(shownSonarFailure(SONAR_TRANSPORT)).toBe(SONAR_TRANSPORT)
  fail(ROUTE_RU)
  await vi.waitFor(() => expect(shownSonarFailure(SONAR_TRANSPORT)).toBe(ROUTE_RU))
  expect(io.invoke.mock.calls.filter(([cmd]) => cmd === 'sonar_connection_check')).toHaveLength(1)
  expect(io.invoke.mock.calls.filter(([cmd]) => cmd === 'account_api')).toHaveLength(2)
  expect(shownSonarFailure(SONAR_SERVER_ERROR)).toBe(SONAR_SERVER_ERROR)
})

it('SVC-10 · отказ транспорта сохраняет вход, отзыв текущей сессии снимает его даже при доступной сети', async () => {
  vi.stubGlobal('navigator', { onLine: true })
  const failure = { current: SONAR_TRANSPORT }
  io.invoke.mockImplementation(async (op: string) => {
    if (op === 'account_status') return { server: 'local', signed_in: true, user: { id: 'fixture' } }
    if (op === 'account_ping') return true
    if (op === 'account_me') throw failure.current
    return null
  })
  await account.init()
  await account.refresh()
  expect(account.signedIn).toBe(true)
  failure.current = 'signed_out'
  await account.refresh()
  expect(account.signedIn).toBe(false)
  expect(account.user).toBeNull()
  expect(account.reachable).toBe(true)
})
