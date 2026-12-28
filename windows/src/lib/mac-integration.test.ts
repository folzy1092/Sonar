import { beforeEach, describe, expect, it, vi } from 'vitest'
import { comboFrom, comboLabel, reservedSystemShortcut } from './hotkeys-core'
import { scaleShortcut } from './window-scale'

const mocked = vi.hoisted(() => ({
  invoke: vi.fn(), isFullscreen: vi.fn(), setFullscreen: vi.fn(), toggleMaximize: vi.fn(),
}))
vi.mock('@tauri-apps/api/core', () => ({ invoke: mocked.invoke }))
vi.mock('@tauri-apps/api/window', () => ({ getCurrentWindow: () => mocked }))
vi.mock('./desktop-platform', () => ({ isMac: true }))
vi.mock('./i18n.svelte', () => ({ t: (s: string) => s }))

describe('Настольные действия macOS', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.stubGlobal('window', { __TAURI_INTERNALS__: {} })
  })

  it('профиль сохраняет логическую Ctrl, а подсказка и нажатие соответствуют системе', () => {
    const e = { key: 'л', code: 'KeyK', metaKey: true, altKey: false, ctrlKey: false, shiftKey: false }
    expect(comboFrom(e)).toBe('Ctrl+KeyK')
    expect(comboFrom(e, false, false)).toBe('Win+KeyK')
    expect(comboFrom({ ...e, ctrlKey: true, metaKey: false })).toBe('Win+KeyK')
    expect(comboLabel('Ctrl+Alt+Shift+Win+KeyF')).toEqual(['⌘', '⌥', '⇧', '⌃', 'F'])
    expect(comboLabel('Ctrl+Alt+KeyF', false)).toEqual(['Ctrl', 'Alt', 'F'])
  })

  it('выход, скрытие, масштаб и полный экран не отнимаем у системы', () => {
    for (const key of ['Ctrl+KeyQ', 'Ctrl+KeyH', 'Ctrl+KeyW', 'Ctrl+Win+KeyF', 'Ctrl+Alt+Space']) {
      expect(reservedSystemShortcut(key)).toBe(true)
      expect(reservedSystemShortcut(key, false)).toBe(false)
    }
    expect(reservedSystemShortcut('Ctrl+KeyJ')).toBe(false)
    const e = { key: '=', metaKey: true, ctrlKey: false, altKey: false, isComposing: false, defaultPrevented: false }
    expect(scaleShortcut(e, 100)).toBe(110)
    expect(scaleShortcut(e, 100, false)).toBeUndefined()
    expect(scaleShortcut({ ...e, ctrlKey: true }, 100)).toBeUndefined()
  })

  it('зелёная кнопка переключает системный полный экран', async () => {
    const { toggleMaximizeWindow, isWindowMaximized } = await import('./tauri')
    mocked.isFullscreen.mockResolvedValueOnce(false).mockResolvedValue(true)
    await toggleMaximizeWindow()
    expect(await isWindowMaximized()).toBe(true)
    await toggleMaximizeWindow()
    expect(mocked.setFullscreen.mock.calls).toEqual([[true], [false]])
    expect(mocked.toggleMaximize).not.toHaveBeenCalled()
  })

  it('не спрашивает доступ при чтении и не передаёт в систему содержание событий', async () => {
    const { macNotificationState, macNotify } = await import('./mac-notifications')
    mocked.invoke.mockResolvedValue('off')
    expect(await macNotificationState()).toBe('off')
    expect(mocked.invoke).toHaveBeenCalledWith('mac_notification_preference', { enabled: undefined })
    for (const type of ['message', 'reaction', 'release'] as const) macNotify(type)
    expect(mocked.invoke.mock.calls.slice(1)).toEqual([
      ['mac_notify', { kind: 0, body: 'Новое сообщение в Sonar' }],
      ['mac_notify', { kind: 1, body: 'Новая реакция на трек' }],
      ['mac_notify', { kind: 2, body: 'Новинки исполнителей' }],
    ])
    mocked.invoke.mockRejectedValue(new Error('unavailable'))
    expect(await macNotificationState(true)).toBe('unavailable')
  })
})
