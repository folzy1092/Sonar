import { afterEach, describe, expect, it, vi } from 'vitest'
import { settings } from './settings.svelte'
import { QUICK_SETTINGS } from './quick-catalog'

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
