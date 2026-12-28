import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { confirm } from '../lib/confirm.svelte'
import { accountScopeChanged } from '../lib/library-scope'
import { toast } from '../lib/toast.svelte'
import { dragFiles, copySelection, MAX_QUEUE_FILES, reviewFiles, watchQueueFiles } from './queue-files'

const { invoke, player, include, listen } = vi.hoisted(() => ({
  invoke: vi.fn(),
  listen: vi.fn(async (_name: string, _on: (e: { payload: number }) => void) => vi.fn()),
  include: vi.fn(),
  player: {
    current: null as null | { ref: string },
    entryIds: [] as number[], order: [] as number[], tracks: [] as { ref: string }[],
    context: 'queue', sharedSessionProtected: false, intentGeneration: 0,
    addToQueue: vi.fn(),
  },
}))
vi.mock('@tauri-apps/api/core', () => ({ invoke }))
vi.mock('@tauri-apps/api/event', () => ({ listen }))
vi.mock('./player.svelte', () => ({ player }))
vi.mock('../lib/offline.svelte', () => ({ offline: { includeQueueFiles: include } }))
vi.mock('../lib/settings.svelte', () => ({ settings: { verifiedProfileStamp: () => 'owner-a' } }))
vi.mock('../lib/format', () => ({ tracksText: (n: number) => String(n) }))
vi.mock('../lib/i18n.svelte', () => ({
  t: (s: string, args?: Record<string, string | number>) => s.replace(/\{(\w+)\}/g, (_, k) => String(args?.[k])),
}))

const tracks = [{ ref: 'local:a' }, { ref: 'local:b' }]
const preview = { id: 4, names: ['Song.wav · A', 'Song.wav · B'], folder: null, skipped: 3, truncated: true }
const accepted = () => invoke.mock.calls.some(([command]) => command === 'queue_files_accept')

function queue() {
  player.current = tracks[0]
  player.tracks = [tracks[0], tracks[0], { ref: 'sc:1' }]
  player.entryIds = [11, 22, 33]
  player.order = [1, 0, 2]
}

describe('Проводник и очередь', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    player.current = null
    player.sharedSessionProtected = false
    player.entryIds = []
    player.order = []
    player.tracks = []
    player.intentGeneration = 0
    invoke.mockImplementation(async (command: string) => {
      if (command === 'queue_drop_preview') return preview
      if (command === 'queue_copy_preview') return { ...preview, skipped: 0, folder: 'Mix', truncated: false }
      if (command === 'queue_files_accept') return { tracks, copied: 1 }
      if (command !== 'queue_files_cancel') throw Error(command)
    })
  })

  it('выдаёт только локальные вхождения текущей очереди без путей и повторных запросов', async () => {
    queue()
    const input = copySelection(new Set([11, 22]))!
    invoke.mockResolvedValueOnce(false)
    await Promise.all([dragFiles(input), dragFiles(input)])
    expect(invoke).toHaveBeenCalledTimes(1)
    expect(invoke).toHaveBeenCalledWith('queue_drag_out', { refs: ['local:a', 'local:a'], scopeToken: 'owner-a' })
    player.sharedSessionProtected = true
    await dragFiles(input)
    player.sharedSessionProtected = false
    await dragFiles({ ids: [33], refs: ['sc:1'] })
    player.entryIds[0] = 77
    await dragFiles(input)
    expect(invoke).toHaveBeenCalledTimes(1)
  })

  it('отпускание в исходном окне не возвращает те же файлы в очередь', async () => {
    queue()
    invoke.mockResolvedValueOnce(false)
    await Promise.all([dragFiles(copySelection(new Set([11]))!), reviewFiles(9)])
    expect(invoke.mock.calls.map(call => call[0])).toEqual(['queue_drag_out', 'queue_files_cancel'])
    expect(confirm.current).toBeFalsy()
  })

  afterEach(() => {
    confirm.answer(false)
    toast.hide()
  })

  it('до подтверждения показывает все имена, число пропусков и ограничение обхода, выход отменяет запрос', async () => {
    const run = reviewFiles(4)
    await vi.waitFor(() => expect(confirm.current?.preview?.lines).toEqual(preview.names))
    expect(confirm.current?.text).toContain('Пропущено: 3')
    expect(confirm.current?.text).toContain('только часть папки')
    expect(confirm.current?.yes).toBe('Добавить и начать воспроизведение')
    expect(accepted()).toBe(false)
    confirm.answer(false)
    await run
    expect(invoke).toHaveBeenCalledWith('queue_files_cancel', { id: 4 })
    expect(player.addToQueue).not.toHaveBeenCalled()
    expect(include).not.toHaveBeenCalled()
  })

  it.each([true, false])('добавляет в указанном порядке после согласия, пустая очередь %s', async (empty) => {
    if (!empty) queue()
    const run = reviewFiles(4)
    await vi.waitFor(() => expect(confirm.current?.yes).toBe(empty ? 'Добавить и начать воспроизведение' : 'В очередь'))
    confirm.answer(true)
    await run
    expect(invoke).toHaveBeenCalledWith('queue_files_accept', { id: 4, scopeToken: 'owner-a' })
    expect(include).toHaveBeenCalledWith(tracks)
    expect(player.addToQueue).toHaveBeenCalledExactlyOnceWith(tracks, false)
    expect(include.mock.invocationCallOrder[0]).toBeLessThan(player.addToQueue.mock.invocationCallOrder[0])
  })

  it('переход в другой профиль закрывает просмотр и отключает старый обработчик', async () => {
    const stop = watchQueueFiles()
    const onDrop = listen.mock.calls[0][1]
    try {
      onDrop({ payload: 4 })
      await vi.waitFor(() => expect(confirm.current).not.toBeNull())
      accountScopeChanged(true)
      expect(confirm.current).toBeNull()
      expect(invoke).toHaveBeenCalledWith('queue_files_cancel', { id: 4 })
      expect(accepted()).toBe(false)
    } finally { stop() }
    onDrop({ payload: 5 })
    expect(invoke).toHaveBeenCalledTimes(2)
  })

  it('запоздавший ответ предыдущего просмотра не вытесняет новый', async () => {
    let done!: (value: typeof preview) => void
    invoke.mockImplementationOnce(() => new Promise(r => { done = r }))
    const old = reviewFiles(3)
    const latest = reviewFiles(4)
    await vi.waitFor(() => expect(confirm.current).not.toBeNull())
    done({ ...preview, id: 3, names: ['Old.wav'] })
    await old
    expect(confirm.current?.preview?.lines).toEqual(preview.names)
    confirm.answer(false)
    await latest
    expect(accepted()).toBe(false)
  })

  it('не запускает музыку после очистки очереди во время просмотра', async () => {
    queue()
    const run = reviewFiles(4)
    await vi.waitFor(() => expect(confirm.current?.yes).toBe('В очередь'))
    player.current = null
    confirm.answer(true)
    await run
    expect(accepted()).toBe(false)
    expect(player.addToQueue).not.toHaveBeenCalled()
  })

  it('не принимает ответ после смены профиля во время записи', async () => {
    let finish!: (data: { tracks: typeof tracks }) => void
    invoke.mockResolvedValueOnce(preview).mockImplementationOnce(() => new Promise(r => { finish = r }))
    const run = reviewFiles(4)
    await vi.waitFor(() => expect(confirm.current).not.toBeNull())
    confirm.answer(true)
    await vi.waitFor(() => expect(accepted()).toBe(true))
    accountScopeChanged(true)
    finish({ tracks })
    await run
    expect(include).not.toHaveBeenCalled()
    expect(player.addToQueue).not.toHaveBeenCalled()
  })

  it('копирует только локальные вхождения, по порядку очереди и с отчётом о пропуске', async () => {
    queue()
    expect(copySelection(new Set([11, 33]))).toBeNull()
    expect(copySelection(new Set([11, 99]))).toBeNull()
    const input = copySelection(new Set([11, 22]))!
    expect(input).toEqual({ ids: [22, 11], refs: ['local:a', 'local:a'] })
    const run = reviewFiles(input)
    await vi.waitFor(() => expect(confirm.current?.title).toContain('«Mix»'))
    confirm.answer(true)
    await run
    expect(accepted()).toBe(true)
    expect(toast.text).toBe('Скопировано: 1 · Пропущено: 1')
    expect(player.addToQueue).not.toHaveBeenCalled()
  })

  it('совпадающий ref нового вхождения не заменяет прежнее согласие', async () => {
    queue()
    const run = reviewFiles(copySelection(new Set([11]))!)
    await vi.waitFor(() => expect(confirm.current).not.toBeNull())
    player.entryIds[0] = 44
    confirm.answer(true)
    await run
    expect(accepted()).toBe(false)
  })

  it('при общей сессии, превышении размера и чужом диалоге окно не открывает', async () => {
    player.sharedSessionProtected = true
    await reviewFiles(4)
    player.sharedSessionProtected = false
    await reviewFiles({ ids: [], refs: Array(MAX_QUEUE_FILES + 1).fill('local:a') })
    const other = confirm.ask({ title: 'Другое', yes: 'Да', no: 'Нет' })
    await reviewFiles(4)
    expect(confirm.current?.title).toBe('Другое')
    confirm.answer(false)
    await other
    expect(invoke).not.toHaveBeenCalled()
  })
})
