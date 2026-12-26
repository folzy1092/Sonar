import { describe, expect, it, vi } from 'vitest'

vi.mock('./sonar-probe', () => ({ sonarProbe: async () => null }))
vi.mock('@tauri-apps/api/app', () => ({ getVersion: async () => '0.0.0' }))
vi.mock('@tauri-apps/plugin-process', () => ({ relaunch: async () => {} }))
const invoke = vi.hoisted(() => vi.fn())
vi.mock('@tauri-apps/api/core', () => ({ invoke, Channel: class { onmessage = vi.fn() } }))
vi.mock('./settings.svelte', () => ({ settings: { get: () => false, load: async () => {} } }))
vi.mock('./offline.svelte', () => ({ offline: { on: false } }))
vi.mock('./tauri', () => ({ isTauri: true }))
vi.mock('./account.svelte', () => ({ account: { user: null } }))

const { updater } = await import('./updater.svelte')

describe('скачивание обновления', () => {
  it('прогресс обновляет только цифры: версия и заметки не меняются, `got` — не чаще раза в 150 мс', async () => {
    vi.useFakeTimers()
    vi.setSystemTime(1_000_000)
    const notes = ['Раз', 'Два']
    invoke.mockResolvedValueOnce({
      version: '1.0.1+417', date: '', notes: notes.map((note) => '- ' + note).join('\n'), mandatory: false, pinned: false,
    })
    await updater.check()
    expect(updater.phase).toBe('available')
    const seen: number[] = []
    const during: [string, string, string[]][] = []
    const state = updater as unknown as { hasUpdate: boolean }
    state.hasUpdate = true
    invoke.mockImplementationOnce(async (command: string, args: { onProgress: { onmessage: (e: unknown) => void } }) => {
        expect(command).toBe('signed_update_download')
        const cb = args.onProgress.onmessage
        cb({ event: 'Started', data: { contentLength: 1000 } })
        cb({ event: 'Progress', data: { chunkLength: 100 } })
        seen.push(updater.got)
        cb({ event: 'Progress', data: { chunkLength: 100 } }) // тот же момент — в интерфейс не идёт
        seen.push(updater.got)
        vi.advanceTimersByTime(200)
        cb({ event: 'Progress', data: { chunkLength: 100 } })
        seen.push(updater.got)
        cb({ event: 'Progress', data: { chunkLength: 700 } }) // хвост в пределах окна — дойдёт по завершении
        seen.push(updater.got)
        during.push([updater.phase, updater.version, [...updater.notes]])
    })
    try {
      await updater.download()
    } finally {
      vi.useRealTimers()
      state.hasUpdate = false
    }
    // expect внутри download() глотает catch стора — проверяем снаружи
    expect(during).toEqual([['downloading', '1.0.1', notes]])
    expect(seen).toEqual([100, 100, 300, 300])
    expect(updater.got).toBe(1000)
    expect(updater.progress).toBe(1)
    expect(updater.phase).toBe('ready')
    expect(updater.version).toBe('1.0.1')
    expect(updater.releaseVersion).toBe('1.0.1+417')
    expect(updater.notes).toEqual(notes)
  })
})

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
