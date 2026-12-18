// Каналы обновлений (docs/UPDATE_CHANNELS.md): «Только мне» идёт прямо в GitHub (Rust `dev_update_*`) и сервер Sonar
// не зовёт; бета перечитывает права из /me при каждой проверке; без сервера «Только мне» держится на сохранённом списке.
import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@tauri-apps/api/app', () => ({ getVersion: async () => '1.1.1+420' }))
vi.mock('@tauri-apps/plugin-process', () => ({ relaunch: async () => {} }))
const invoke = vi.hoisted(() => vi.fn())
vi.mock('@tauri-apps/api/core', () => ({ invoke, Channel: class { onmessage = vi.fn() } }))
vi.mock('./tauri', () => ({ isTauri: true }))
const store = vi.hoisted(() => new Map<string, unknown>())
vi.mock('./settings.svelte', () => ({
  settings: { get: (key: string) => store.get(key), set: (key: string, value: unknown) => store.set(key, value), load: async () => {} },
}))
vi.mock('./offline.svelte', () => ({ offline: { on: false } }))
const account = vi.hoisted(() => ({
  user: null as { id: string; build_channels?: unknown } | null,
  signedIn: true,
  reread: vi.fn(),
}))
vi.mock('./account.svelte', () => ({ account }))

const { updater, channelRights, selectedChannel } = await import('./updater.svelte')

/** Команды Rust, которые ходят на сервер Sonar. */
const SERVER_COMMANDS = ['signed_update_check', 'signed_update_download', 'signed_update_install', 'update_history', 'account_me']
const ALL = ['dev', 'beta', 'release']
const DETAILS = { version: '1.1.1+429', date: '2026-12-18T05:26:03Z', notes: 'Исправлено:\n- текст песни', mandatory: false, pinned: false }

const called = () => invoke.mock.calls.map((call) => call[0] as string)

beforeEach(() => {
  invoke.mockReset()
  account.reread.mockReset()
  account.user = null
  account.signedIn = true
  store.clear()
  store.set('update.auto_download', false)
  store.set('update.known_channels', [])
  updater.phase = 'idle'
  updater.notice = null
})

describe('«Только мне» — прямо с GitHub', () => {
  it('проверка, скачивание и установка не зовут сервер Sonar и не перечитывают /me', async () => {
    account.user = { id: 'me', build_channels: ALL }
    store.set('update.channel', 'dev')
    invoke.mockImplementation(async (command: string) => (command === 'dev_update_check' ? DETAILS : undefined))
    await updater.check()
    expect(updater.phase).toBe('available')
    expect(updater.version).toBe('1.1.1')
    expect(updater.notes).toEqual(['текст песни'])
    await updater.download()
    expect(updater.phase).toBe('ready')
    await updater.install()
    expect(called()).toEqual(['dev_update_check', 'dev_update_download', 'dev_update_install'])
    expect(invoke.mock.calls[0][1]).toBeUndefined()
    expect(account.reread).not.toHaveBeenCalled()
  })

  it('сервер Sonar не ответил на /me — канал виден по сохранённому списку и работает', async () => {
    account.user = null
    store.set('update.known_channels', ALL)
    store.set('update.channel', 'dev')
    expect(selectedChannel()).toBe('dev')
    expect(channelRights()).toEqual({ build_channels: ALL })
    invoke.mockResolvedValueOnce(null)
    await updater.check()
    expect(updater.phase).toBe('none')
    expect(called()).toEqual(['dev_update_check'])
  })

  it('после выхода (список стёрт) «Только мне» не берётся: релиз через сервер', async () => {
    account.user = null
    account.signedIn = false
    store.set('update.channel', 'dev')
    invoke.mockResolvedValueOnce(null)
    await updater.check()
    expect(called()).toEqual(['signed_update_check'])
    expect(invoke.mock.calls[0][1]).toMatchObject({ channel: 'release' })
  })

  it('ошибки GitHub различаются: лимит — с минутами до повтора', async () => {
    account.user = { id: 'me', build_channels: ALL }
    store.set('update.channel', 'dev')
    const cases: [string, string][] = [
      ['update:rate_limited:12: GitHub rate limit reached', 'GitHub ограничил число запросов — повтори через 12 мин'],
      ['update:offline: No network connection', 'Нет связи с GitHub — проверь интернет'],
      ['update:github_unavailable: GitHub is unavailable', 'GitHub не отвечает — попробуй позже'],
      ['update:no_builds: No suitable builds on GitHub', 'На GitHub нет подходящих сборок'],
      ['update:verification_failed: Update verification failed', 'Сборка не прошла проверку — файл не установлен'],
      ['update:timeout: GitHub did not respond in time', 'GitHub не ответил вовремя'],
    ]
    for (const [raw, shown] of cases) {
      invoke.mockRejectedValueOnce(raw)
      await updater.check()
      expect(updater.phase).toBe('error')
      expect(updater.error).toBe(shown)
    }
    expect(called().every((command) => command === 'dev_update_check')).toBe(true)
  })

  it('GitHub молчит — проверка не висит: через 50 с ошибка «не ответил вовремя»', async () => {
    vi.useFakeTimers()
    try {
      account.user = { id: 'me', build_channels: ALL }
      store.set('update.channel', 'dev')
      invoke.mockImplementationOnce(() => new Promise(() => {}))
      const done = updater.check()
      await vi.advanceTimersByTimeAsync(50_000)
      await done
      expect(updater.phase).toBe('error')
      expect(updater.error).toBe('GitHub не ответил вовремя')
    } finally {
      vi.useRealTimers()
    }
  })

  it('история версий — из GitHub, без сервера', async () => {
    account.user = { id: 'me', build_channels: ALL }
    store.set('update.channel', 'dev')
    const fetch = vi.fn(async () => ({ ok: true, json: async () => [] }))
    vi.stubGlobal('fetch', fetch)
    try {
      updater.changelog = null
      await updater.loadChangelog()
      expect(called()).not.toContain('update_history')
      expect(fetch.mock.calls.map((call) => String((call as unknown[])[0]))).toEqual([
        expect.stringContaining('raw.githubusercontent.com'),
        expect.stringContaining('api.github.com'),
      ])
    } finally {
      vi.unstubAllGlobals()
      updater.changelog = null
    }
  })
})

describe('«Бета» — через сервер Sonar, права заново при каждой проверке', () => {
  it('доступ есть — бета с сервера', async () => {
    account.user = { id: 'me', build_channels: ['beta', 'release'] }
    store.set('update.channel', 'beta')
    account.reread.mockResolvedValueOnce({ id: 'me', build_channels: ['beta', 'release'] })
    invoke.mockResolvedValueOnce(DETAILS)
    await updater.check()
    expect(account.reread).toHaveBeenCalledTimes(1)
    expect(called()).toEqual(['signed_update_check'])
    expect(invoke.mock.calls[0][1]).toMatchObject({ channel: 'beta', accountId: 'me' })
    expect(updater.notice).toBeNull()
    expect(updater.phase).toBe('available')
  })

  it('доступа нет — проверяем «Для всех» и честно пишем, что бета недоступна', async () => {
    account.user = { id: 'me', build_channels: ['beta', 'release'] }
    store.set('update.channel', 'beta')
    account.reread.mockResolvedValueOnce({ id: 'me', build_channels: ['release'] })
    invoke.mockResolvedValue(DETAILS)
    await updater.check()
    expect(called()).toEqual(['signed_update_check'])
    expect(invoke.mock.calls[0][1]).toMatchObject({ channel: 'release' })
    expect(updater.notice).toBe('beta_denied')
    // скачивание — тем же каналом, что проверяли
    await updater.download()
    expect(invoke.mock.calls[1]).toEqual(['signed_update_download', expect.objectContaining({ channel: 'release' })])
  })

  it('сервер Sonar не ответил — ошибка про доступ к бете, без тихого перехода на другой источник', async () => {
    account.user = { id: 'me', build_channels: ['beta', 'release'] }
    store.set('update.channel', 'beta')
    account.reread.mockRejectedValueOnce(new Error('error sending request'))
    await updater.check()
    expect(updater.phase).toBe('error')
    expect(updater.error).toBe('Не удалось проверить доступ к бете: сервер Sonar не отвечает')
    expect(called()).toEqual([])
    expect(updater.notice).toBeNull()
  })

  it('/me висит — через 20 с та же ошибка, проверка не висит', async () => {
    vi.useFakeTimers()
    try {
      account.user = { id: 'me', build_channels: ['beta', 'release'] }
      store.set('update.channel', 'beta')
      account.reread.mockImplementationOnce(() => new Promise(() => {}))
      const done = updater.check()
      await vi.advanceTimersByTimeAsync(20_000)
      await done
      expect(updater.error).toBe('Не удалось проверить доступ к бете: сервер Sonar не отвечает')
      expect(called()).toEqual([])
    } finally {
      vi.useRealTimers()
    }
  })

  it('свежий /me дал «Только мне» при выбранном dev — идём в GitHub', async () => {
    account.user = { id: 'me', build_channels: ['beta', 'release'] }
    store.set('update.channel', 'dev')
    account.reread.mockResolvedValueOnce({ id: 'me', build_channels: ALL })
    invoke.mockResolvedValueOnce(null)
    await updater.check()
    expect(called()).toEqual(['dev_update_check'])
  })
})

describe('«Для всех»', () => {
  it('сервер Sonar, без перечитывания прав и без GitHub', async () => {
    account.user = { id: 'me', build_channels: ALL }
    store.set('update.channel', 'stable')
    invoke.mockResolvedValueOnce(null)
    await updater.check()
    expect(called()).toEqual(['signed_update_check'])
    expect(invoke.mock.calls[0][1]).toMatchObject({ channel: 'release' })
    expect(account.reread).not.toHaveBeenCalled()
    expect(SERVER_COMMANDS).toContain(called()[0])
  })
})
