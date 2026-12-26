import { describe, expect, it, vi } from 'vitest'
import { SyncStatus, type Category } from './sync-status.svelte'

const session = 'v2-0000000000000001'
const next = 'v2-0000000000000003'
const ready = { state: 'ready' as const, session, library: 10, plays: 0, images: 2, lastSuccessMs: 1_700_000_000_000 }
const done = { pushed: 0, pulled: 0, plays: 0 }
const empty = { ...ready, library: 0, images: 0 }

function deferred<T>() {
  let resolve!: (result: T) => void
  const wait = new Promise<T>(accept => { resolve = accept })
  return { wait, resolve }
}

function setup() {
  const auth = { online: true, stamp: session as string | undefined }
  const client = {
    syncStatus: vi.fn(async (): Promise<Omit<typeof ready, 'state'> & { state: 'ready' | 'other_owner' | 'unavailable' }> => ready),
    syncNow: vi.fn(async (_only?: Category, _session?: string): Promise<typeof done & { remaining?: number; more?: boolean; unconfirmed?: number }> => done),
  }
  const notify = vi.fn()
  const sync = new SyncStatus(client, () => auth.online, () => auth.stamp, notify)
  return { auth, client, notify, sync }
}

describe('Синхронизация в настройках', () => {
  it('отклонённая запись и опустевшая без скачивания очередь не дают ложный успех', async () => {
    for (const kind of ['library', 'plays', 'images'] as const) {
      const { client, sync, notify } = setup()
      client.syncStatus.mockResolvedValueOnce({ ...ready, plays: 1 })
      await sync.refresh()
      client.syncNow.mockResolvedValueOnce({ ...done, unconfirmed: kind === 'library' ? 1 : 0 })
      client.syncStatus.mockResolvedValueOnce(empty)
      await sync.run(kind)
      expect(notify).toHaveBeenCalledWith('unconfirmed')
    }
  })

  it('показывает только непустые категории, время и числа без метки входа', async () => {
    const { sync, client } = setup()
    await sync.refresh()
    expect(sync.view).toEqual({
      state: 'ready', lastSuccessMs: ready.lastSuccessMs,
      pending: [{ category: 'library', count: 10 }, { category: 'images', count: 2 }],
    })
    await sync.run('plays')
    expect(client.syncNow).not.toHaveBeenCalled()
  })

  it.each(['library', 'plays', 'images', undefined] as const)('передаёт только выбранный раздел %s и тот же вход', async only => {
    const { sync, client, notify } = setup()
    client.syncStatus.mockResolvedValueOnce({ ...ready, plays: 8 }).mockResolvedValueOnce(empty)
    if (only === 'images') client.syncNow.mockResolvedValueOnce({ ...done, pulled: 2 })
    if (only === 'plays') client.syncNow.mockResolvedValueOnce({ ...done, plays: 8 })
    await sync.refresh()
    await sync.run(only)
    expect(client.syncNow).toHaveBeenCalledExactlyOnceWith(only, session)
    expect(client.syncStatus).toHaveBeenCalledTimes(2)
    expect(notify).toHaveBeenCalledExactlyOnceWith('complete')
    expect(sync.busy).toBeNull()
  })

  it.each(['library', undefined] as const)('учитывает незавершённое получение с сервера для %s', async only => {
    const { sync, client, notify } = setup()
    client.syncStatus.mockResolvedValueOnce(ready).mockResolvedValueOnce(empty)
    client.syncNow.mockResolvedValueOnce({ ...done, more: true, remaining: 0 })
    await sync.refresh()
    await sync.run(only)
    expect(notify).toHaveBeenCalledExactlyOnceWith('more')
  })

  it('не восстанавливает отложенное состояние после смены владельца', async () => {
    const { sync, client, auth } = setup()
    const late = deferred<typeof ready>()
    client.syncStatus.mockReturnValueOnce(late.wait)
    const previous = sync.refresh()
    sync.reset()
    auth.stamp = next
    client.syncStatus.mockResolvedValueOnce({ ...empty, session: next })
    await sync.refresh()
    late.resolve(ready)
    await previous
    expect(sync.view).toEqual({ state: 'ready', lastSuccessMs: empty.lastSuccessMs, pending: [] })
  })

  it('при частичном успехе не сообщает, что всё готово', async () => {
    const { sync, client, notify } = setup()
    await sync.refresh()
    await sync.run('images')
    expect(notify).toHaveBeenCalledWith('pending')
    client.syncNow.mockResolvedValueOnce({ ...done, remaining: 2 })
    client.syncStatus.mockResolvedValueOnce(empty)
    await sync.run()
    expect(notify.mock.calls).toEqual([['pending'], ['pending']])
  })

  it.each(['other_owner', 'unavailable'] as const)('для %s не показывает чужие данные и не делает обмен', async state => {
    const { sync, client } = setup()
    client.syncStatus.mockResolvedValue({ ...ready, state })
    await sync.refresh()
    expect(sync.view).toEqual({ state })
    await sync.run()
    await sync.run('images')
    expect(client.syncNow).not.toHaveBeenCalled()
  })

  it('в офлайне разрешено чтение локального состояния, без повтора и полного обмена', async () => {
    const { auth, client, sync } = setup()
    auth.online = false
    await sync.refresh()
    expect(sync.view.state).toBe('ready')
    await sync.run()
    await sync.run('library')
    expect(client.syncNow).not.toHaveBeenCalled()
  })

  it('не показывает текст ошибки или возвращённые служебные поля', async () => {
    const { sync, client, notify } = setup()
    client.syncStatus.mockRejectedValueOnce(new Error('internal text'))
    await sync.refresh()
    expect(sync.view).toEqual({ state: 'unavailable' })
    await sync.refresh()
    client.syncNow.mockRejectedValueOnce(new Error('internal text'))
    await sync.run('library')
    expect(notify).toHaveBeenCalledExactlyOnceWith('failed')
    expect(JSON.stringify(sync.view)).not.toContain(session)
    expect(sync.busy).toBeNull()
  })

  it('блокирует двойное нажатие, не возвращает старый счётчик после обмена', async () => {
    const { sync, client } = setup()
    await sync.refresh()
    const late = deferred<typeof ready>()
    client.syncStatus.mockReturnValueOnce(late.wait).mockResolvedValueOnce(empty)
    const background = sync.refresh()
    const sent = sync.run('images')
    expect(sync.busy).toBe('images')
    await sync.run('library')
    await sync.run()
    await sent
    late.resolve(ready)
    await background
    expect(client.syncNow).toHaveBeenCalledTimes(1)
    expect(sync.view).toEqual({ state: 'ready', pending: [], lastSuccessMs: ready.lastSuccessMs })
  })

  it('при смене владельца игнорирует позднюю отправку и клик от прежней строки', async () => {
    const { sync, client, auth, notify } = setup()
    await sync.refresh()
    const oldClick = sync.action(sync.view, 'images')
    const sent = deferred<typeof done>()
    client.syncNow.mockReturnValueOnce(sent.wait)
    const active = sync.run('library')
    sync.reset()
    auth.stamp = next
    client.syncStatus.mockResolvedValue({ ...ready, session: next })
    await sync.refresh()
    oldClick()
    sent.resolve(done)
    await active
    expect(client.syncNow).toHaveBeenCalledExactlyOnceWith('library', session)
    expect(notify).not.toHaveBeenCalled()
    await sync.run('images')
    expect(client.syncNow).toHaveBeenLastCalledWith('images', next)
  })

  it('не использует старый статус при несовпадении поколения с местным профилем', async () => {
    const { sync, client, auth } = setup()
    await sync.refresh()
    auth.stamp = next
    await sync.run('library')
    expect(client.syncNow).not.toHaveBeenCalled()
    expect(sync.view).toEqual({ state: 'unavailable' })
  })

  it('без корректной метки входа нет доступных операций', async () => {
    const { sync, client, auth } = setup()
    auth.stamp = undefined
    client.syncStatus.mockResolvedValueOnce({ ...ready, session: '' })
    await sync.refresh()
    await sync.run('library')
    expect(sync.view).toEqual({ state: 'unavailable' })
    expect(client.syncNow).not.toHaveBeenCalled()
  })
})
