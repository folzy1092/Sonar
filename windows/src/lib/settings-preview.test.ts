import { afterEach, describe, expect, it, vi } from 'vitest'
import { settings } from './settings.svelte'
import { QUICK_SETTINGS } from './quick-catalog'

const invoke = vi.hoisted(() => vi.fn())
vi.mock('@tauri-apps/api/core', async (original) => ({ ...await original<object>(), invoke }))

describe('fixed Windows presentation preferences', () => {
  afterEach(() => settings.replaceProfileOverrides({ scopeToken: 'empty', values: [], available: true }))
  it('legacy account and scoped profiles cannot silently set weight or icon', () => {
    settings.projectCommittedPreset({ 'appearance.app_icon': 'echo', 'appearance.font_weight': '700' })
    expect(settings.normalValue('appearance.font_weight')).toBe('auto')
    expect(settings.normalValue('appearance.app_icon')).toBe('puff')
    settings.replaceProfileOverrides({ scopeToken: 'legacy', values: [['appearance.app_icon', 'black'], ['appearance.font_weight', '400']], available: true })
    expect(settings.get('appearance.font_weight')).toBe('auto')
    expect(settings.get('appearance.app_icon')).toBe('puff')
    expect(QUICK_SETTINGS.some(s => s.title === 'Жирность шрифта')).toBe(false)
  })
})

describe('предпросмотр эффектов из переносимого профиля', () => {
  afterEach(() => {
    invoke.mockReset()
    settings.replaceProfileOverrides({ values: [] })
  })

  it('последний выбор виден сразу, переход между сессиями убирает ожидание, плеер сохраняет прежний эффект', async () => {
    let release!: () => void
    invoke.mockImplementation(() => new Promise(resolve => {
      release = () => resolve({ scopeToken: 'first', accepted: { key: 'appearance.anim_track', value: 'signal' }, values: [] })
    }))
    const key = 'appearance.anim_track'
    settings.replaceProfileOverrides({ scopeToken: 'first', values: [[key, 'echo']] })
    settings.set(key, 'signal')
    expect(settings.previewChoice(key)).toBe('signal')
    expect(settings.get(key)).toBe('echo')
    await vi.waitFor(() => expect(invoke).toHaveBeenCalledWith('set_profile_v2_preference', { scopeToken: 'first', key, value: 'signal' }))
    settings.set(key, 'edge')
    expect(settings.previewChoice(key)).toBe('edge')
    settings.replaceProfileOverrides({ scopeToken: 'second', values: [[key, 'echo']] })
    expect(settings.previewChoice(key)).toBe('echo')
    release()
    await new Promise(resolve => setTimeout(resolve, 0))
    expect(settings.previewChoice(key)).toBe('echo')
    expect(invoke).toHaveBeenCalledTimes(1)
  })
})
