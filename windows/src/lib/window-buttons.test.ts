import { describe, expect, it } from 'vitest'
import { defaultWindowButtons, windowButtonsLook } from './window-buttons'

describe('windowButtonsLook', () => {
  it('выбирает стиль системы при первом запуске', () => {
    expect(defaultWindowButtons('MacIntel')).toBe('macos')
    expect(defaultWindowButtons('MacArm64')).toBe('macos')
    expect(defaultWindowButtons('Win32')).toBe('windows')
    expect(defaultWindowButtons('')).toBe('windows')
  })

  it('keeps an explicit choice whatever the platform', () => {
    expect(windowButtonsLook('macos', 'Win32')).toBe('macos')
    expect(windowButtonsLook('windows', 'MacIntel')).toBe('windows')
  })

  it('maps legacy auto to Windows', () => {
    expect(windowButtonsLook('auto', 'Win32')).toBe('windows')
    expect(windowButtonsLook('auto', 'MacIntel')).toBe('windows')
    expect(windowButtonsLook('auto', '')).toBe('windows')
  })
})
