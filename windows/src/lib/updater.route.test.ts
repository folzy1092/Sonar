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

describe('«Только мне» — подписанный выбор владельца', () => {
  it('проверяет, скачивает и устанавливает только по подписанным серверным командам', async () => {
    account.user = { id: 'me', build_channels: ALL }
    store.set('update.channel', 'dev')
    invoke.mockImplementation(async (command: string) => (command === 'signed_update_check' ? DETAILS : undefined))
    await updater.check()
    expect(updater.phase).toBe('available')
    expect(updater.version).toBe('1.1.1')
    expect(updater.notes).toEqual(['текст песни'])
    await updater.download()
    expect(updater.phase).toBe('ready')
    await updater.install()
    expect(called()).toEqual(['signed_update_check', 'signed_update_download', 'signed_update_install'])
    for (const [, args] of invoke.mock.calls) expect(args).toMatchObject({ channel: 'dev', accountId: 'me' })
  })

  it('сохранённые права — подсказка для меню, серверная ошибка не открывает запасной GitHub', async () => {
    account.user = null
    store.set('update.known_channels', ALL)
    store.set('update.channel', 'dev')
    expect(selectedChannel()).toBe('dev')
    expect(channelRights()).toEqual({ build_channels: ALL })
    invoke.mockRejectedValueOnce('Update feed not found')
    await updater.check()
    expect(updater.phase).toBe('error')
    expect(called()).toEqual(['signed_update_check'])
  })

  it('после выхода не спрашивает выбранную приватную сборку', async () => {
    account.signedIn = false
    store.set('update.channel', 'dev')
    store.set('update.known_channels', ALL)
    invoke.mockResolvedValueOnce(null)
    await updater.check()
    expect(called()).toEqual(['signed_update_check'])
    expect(invoke.mock.calls[0][1]).toMatchObject({ channel: 'release' })
  })

  it('если владелец ещё не выбрал сборку, не запрашивает даже входящий список GitHub', async () => {
    account.user = { id: 'me', build_channels: ALL }
    store.set('update.channel', 'dev')
    invoke.mockResolvedValueOnce(null)
    const fetch = vi.fn()
    vi.stubGlobal('fetch', fetch)
    try {
      await updater.check()
      updater.changelog = null
      await updater.loadChangelog()
      expect(updater.phase).toBe('none')
      expect(called()).toEqual(['signed_update_check'])
      expect(fetch).not.toHaveBeenCalled()
    } finally {
      vi.unstubAllGlobals()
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

  it('свежий /me дал «Только мне» при выбранном dev — идём в подписанную ленту выбора', async () => {
    account.user = { id: 'me', build_channels: ['beta', 'release'] }
    store.set('update.channel', 'dev')
    account.reread.mockResolvedValueOnce({ id: 'me', build_channels: ALL })
    invoke.mockResolvedValueOnce(null)
    await updater.check()
    expect(called()).toEqual(['signed_update_check'])
    expect(invoke.mock.calls[0][1]).toMatchObject({ channel: 'dev' })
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
