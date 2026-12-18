import { afterEach, expect, it, vi } from 'vitest'

const f = vi.hoisted(() => ({ user: { id: 'a' }, offline: { on: true }, invoke: vi.fn() }))
vi.mock('./account.svelte', () => ({ account: { get user() { return f.user } } }))
vi.mock('./offline.svelte', () => ({ offline: f.offline }))
vi.mock('./tauri', () => ({ isTauri: true }))
vi.mock('@tauri-apps/api/core', () => ({ invoke: f.invoke }))
vi.mock('./api', () => ({ api: { servicesStatus: async () => Object.fromEntries(
  ['soundcloud','yandex','spotify','youtube'].map(k => [k, { connected: false }])) } }))

import { firstArtists } from './first-artists.svelte'
afterEach(() => { firstArtists.selectAccount(null); vi.unstubAllGlobals(); vi.clearAllMocks() })

it('persists an explicit offline skip for its account and sends it only when the server confirms pending', async () => {
  const values = new Map<string,string>()
  vi.stubGlobal('localStorage', { getItem: (k: string) => values.get(k) ?? null,
    setItem: (k: string, v: string) => values.set(k, v) })
  firstArtists.selectAccount('a')
  firstArtists.skipForAccount()
  expect(values.get('sonar.firstArtists.a.skip')).toBe('1')
  expect(f.invoke).not.toHaveBeenCalled()

  f.user = { id: 'b' }
  firstArtists.selectAccount('b')
  expect(firstArtists.pendingSkip).toBe(false)
  f.user = { id: 'a' }
  firstArtists.selectAccount('a')
  expect(firstArtists.pendingSkip).toBe(true)
  f.offline.on = false
  f.invoke.mockImplementation(async (cmd: string) => ({ status: cmd === 'starter_artists_commit' ? 'skipped' : 'pending',
    artists: [], pendingService: null, connectionGeneration: null }))
  await firstArtists.refresh()
  expect(f.invoke).toHaveBeenCalledWith('starter_artists_commit', { artists: [] })
  expect(firstArtists.pendingSkip).toBe(false)
  expect(values.get('sonar.firstArtists.a.skip')).toBe('')
})
