import { describe, expect, it, vi } from 'vitest'

vi.mock('@tauri-apps/api/app', () => ({ getVersion: async () => '0.0.0' }))
vi.mock('@tauri-apps/plugin-updater', () => ({ check: async () => null }))
vi.mock('@tauri-apps/plugin-process', () => ({ relaunch: async () => {} }))
vi.mock('@tauri-apps/api/core', () => ({ invoke: async () => null }))
vi.mock('./settings.svelte', () => ({ settings: { get: () => false, load: async () => {} } }))
vi.mock('./offline.svelte', () => ({ offline: { on: false } }))
vi.mock('./account.svelte', () => ({ account: { user: null } }))

const { updater } = await import('./updater.svelte')

describe('установка обновления', () => {
  it('нечего ставить (нет настоящего обновления) — фаза не залипает на «installing»', async () => {
    updater.phase = 'ready'
    await updater.install()
    expect(updater.phase).toBe('ready')
  })

  it('вне фазы «скачано» установка ничего не делает', async () => {
    updater.phase = 'available'
    await updater.install()
    expect(updater.phase).toBe('available')
  })
})
