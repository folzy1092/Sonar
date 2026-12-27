import { beforeEach, describe, expect, it, vi } from 'vitest'

const probe = vi.hoisted(() => vi.fn(async (_forUpdate?: boolean): Promise<string|null> => null))
vi.mock('./sonar-probe', () => ({ sonarProbe: probe }))
vi.mock('@tauri-apps/api/app', () => ({ getVersion: async () => '1.1.1+420' }))
vi.mock('@tauri-apps/plugin-process', () => ({ relaunch: async () => {} }))
const invoke = vi.hoisted(() => vi.fn())
vi.mock('@tauri-apps/api/core', () => ({ invoke, Channel: class { onmessage = vi.fn() } }))
vi.mock('./tauri', () => ({ isTauri: true }))
const store = vi.hoisted(() => new Map<string, unknown>())
vi.mock('./settings.svelte', () => ({
  settings: { get: (key: string) => store.get(key), set: (key: string, value: unknown) => store.set(key, value), load: async () => {} },
}))
const offline = vi.hoisted(() => ({ on: false }))
vi.mock('./offline.svelte', () => ({ offline }))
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
  updater.clearChoice()
  offline.on = false
})

describe('Заметки к установленной сборке', () => {
  it.each(['Исправлено:\n- Исправлен шрифт.', ''])('не подмешивает историю версии в готовый диапазон: %s', async (notes) => {
    account.user = { id: 'tester', build_channels: ALL }
    store.set('update.channel', 'beta')
    invoke.mockImplementation(async (command: string) => command === 'signed_update_check'
      ? { ...DETAILS, version: '1.2.0+615', notes, has_range_notes: true }
      : { items: [{ version: '1.2.0+615', notes: 'Добавлено:\n- Старая функция' }] })
    await updater.check()
    await updater.loadChangelog()
    expect(updater.detailSections).toEqual(notes ? [{ kind: 'fixed', items: ['Исправлен шрифт.'] }] : [])
  })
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
    expect(updater.error).toBe('Не удалось проверить доступ к бете. Попробуй позже.')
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
      expect(updater.error).toBe('Не удалось проверить доступ к бете. Попробуй позже.')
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

describe('reviewed subscriber beta is a separate opt-in', () => {
  it('sends reviewed scope through check, download and install without tester rights', async () => {
    account.user = { id: 'A', build_channels: ['release'] }
    store.set('update.reviewed_account', 'A')
    invoke.mockImplementation(async (op: string) => op === 'signed_update_reviewed_capability' ? true : op === 'signed_update_check' ? DETAILS : undefined)
    await updater.check()
    await updater.download()
    await updater.install()
    expect(called()).toEqual(['signed_update_reviewed_capability', 'signed_update_check', 'signed_update_download', 'signed_update_install'])
    for (const [, args] of invoke.mock.calls.slice(1)) expect(args).toMatchObject({ reviewed: true, accountId: 'A', channel: 'beta' })
    expect(account.reread).not.toHaveBeenCalled()
  })

  it('does not request the tester or stable feed when subscriber grant disappears', async () => {
    account.user = { id: 'A', build_channels: ['beta', 'release'] }
    store.set('update.reviewed_account', 'A')
    invoke.mockResolvedValue(false)
    await updater.check()
    expect(called()).toEqual(['signed_update_reviewed_capability'])
    expect(updater.phase).toBe('error')
  })

  it('rejects a late capability after switching to another account, and does not inherit opt-in', async () => {
    account.user = { id: 'A', build_channels: ['release'] }
    store.set('update.reviewed_account', 'A')
    invoke.mockImplementationOnce(async () => { account.user = { id: 'B', build_channels: ['release'] }; return true })
    await updater.check()
    expect(called()).toEqual(['signed_update_reviewed_capability'])
    invoke.mockResolvedValueOnce(null)
    await updater.check()
    expect(invoke.mock.calls.at(-1)).toEqual(['signed_update_check', expect.objectContaining({ reviewed: false, channel: 'release', accountId: 'B' })])
  })

  it('clearing opt-in after checking refuses an old reviewed download even for a tester', async () => {
    account.user = { id: 'A', build_channels: ['beta', 'release'] }
    store.set('update.channel', 'beta')
    store.set('update.reviewed_account', 'A')
    invoke.mockResolvedValueOnce(true).mockResolvedValueOnce(DETAILS)
    await updater.check()
    store.delete('update.reviewed_account')
    await updater.download()
    expect(called()).not.toContain('signed_update_download')
    expect(updater.phase).toBe('error')
  })
})

describe('история обновлений не оставляет пустую загрузку', () => {
  it.each(['dev', 'reviewed', 'offline'])('показывает заметки сборки в режиме %s без запроса публичной истории', async (mode) => {
    account.user = { id: 'me', build_channels: ALL }
    if (mode === 'dev') store.set('update.channel', 'dev')
    if (mode === 'reviewed') store.set('update.reviewed_account', 'me')
    updater.current = '1.1.1'
    // First resolve a real offer, then open its notes under the restricted mode.
    invoke.mockImplementation(async (command: string) => command === 'signed_update_reviewed_capability' ? true : {
      ...DETAILS, version: '1.2.0+446', notes: 'Заметка проверочной сборки',
    })
    await updater.check()
    invoke.mockClear()
    offline.on = mode === 'offline'
    await updater.loadChangelog()
    expect(updater.historyAllowed).toBe(false)
    expect(updater.historyPending).toBe(false)
    expect(invoke).not.toHaveBeenCalled()
    expect(updater.detailSections.flatMap((s) => s.items)).toEqual(['Заметка проверочной сборки'])
  })

  it('не применяет историю от старого аккаунта после смены канала', async () => {
    account.user = { id: 'me', build_channels: ALL }
    store.set('update.channel', 'beta')
    let answer!: (result: unknown) => void
    invoke.mockReturnValueOnce(new Promise((resolve) => { answer = resolve }))
    const loading = updater.loadChangelog()
    expect(updater.historyPending).toBe(true)
    updater.clearChoice()
    account.user = { id: 'another' }
    store.set('update.channel', 'release')
    answer({ items: [{ version: '1.2.1', notes: 'Чужая закрытая заметка' }] })
    await loading
    expect(updater.historyPending).toBe(false)
    expect(updater.changelog).toBeNull()
  })

  it('не показывает уже загруженную историю беты после смены прав у того же аккаунта', async () => {
    account.user = { id: 'me', build_channels: ALL }
    store.set('update.channel', 'beta')
    invoke.mockResolvedValueOnce({ items: [{ version: '1.2.1', notes: 'Закрытая заметка' }] })
    await updater.loadChangelog()
    expect(updater.historyEntries).toHaveLength(1)
    account.reread.mockResolvedValueOnce(account.user)
    invoke.mockResolvedValueOnce(DETAILS)
    await updater.check()
    expect(updater.notes).toEqual(['текст песни'])
    account.user = { id: 'me', build_channels: ['release'] }
    expect(updater.notes).toEqual([])
    expect(updater.detailSections.flatMap((section) => section.items)).not.toContain('текст песни')
    expect(updater.historyEntries).toEqual([])
    invoke.mockResolvedValueOnce({ items: [{ version: '1.2.1', notes: 'Публичная заметка' }] })
    await updater.loadChangelog()
    expect(updater.historyEntries[0].changes).toEqual(['Публичная заметка'])
    offline.on = true
    expect(updater.historyEntries[0].changes).toEqual(['Публичная заметка'])
  })

  it('при отказе бета-истории завершает загрузку без запасного GitHub', async () => {
    account.user = { id: 'me', build_channels: ALL }
    store.set('update.channel', 'beta')
    invoke.mockRejectedValueOnce('нет доступа')
    const fetch = vi.fn()
    vi.stubGlobal('fetch', fetch)
    try {
      await updater.loadChangelog()
      expect(updater.historyPending).toBe(false)
      expect(updater.changelog).toEqual([])
      expect(fetch).not.toHaveBeenCalled()
    } finally { vi.unstubAllGlobals() }
  })
})

describe('последовательная сетевая диагностика не меняет решение об обновлении', () => {
  it('показывает подсказку о маршруте только при ошибке соединения с официальным Sonar', async () => {
    const { SONAR_TRANSPORT, ROUTE_RU } = await import('./sonar-connection')
    probe.mockResolvedValueOnce(ROUTE_RU)
    invoke.mockRejectedValueOnce(SONAR_TRANSPORT)
    await updater.check()
    expect(updater.error).toBe(ROUTE_RU)
    expect(probe).toHaveBeenLastCalledWith(true)
    expect(called()).toEqual(['signed_update_check'])
  })
  it('ошибка 503 не превращается в совет про VPN, даже если диагностика вернула такую подсказку', async () => {
    const { SONAR_SERVER_ERROR, ROUTE_RU } = await import('./sonar-connection')
    probe.mockResolvedValueOnce(ROUTE_RU)
    invoke.mockRejectedValueOnce(SONAR_SERVER_ERROR)
    await updater.check()
    expect(updater.error).toBe(SONAR_SERVER_ERROR)
  })
  it('независимая точка не блокирует найденный релиз и не вызывается в офлайне', async () => {
    probe.mockReset()
    probe.mockImplementationOnce(() => new Promise<null>(() => {}))
    invoke.mockResolvedValueOnce(DETAILS)
    await updater.check()
    expect(updater.phase).toBe('available')
    offline.on = true
    await updater.check()
    expect(probe).toHaveBeenCalledTimes(1)
  })
})
