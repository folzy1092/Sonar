import { describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { settings } from './settings.svelte'
import { api } from './api'
import { setWindowScale } from './window-scale.svelte'

describe('scale is owned by setting commit', () => {
  it('only requests the scoped settings edit when a profile is unavailable', () => {
    const direct = vi.spyOn(api, 'setZoom').mockResolvedValue(undefined)
    const base = vi.spyOn(api, 'setSetting').mockResolvedValue(undefined)
    try {
      // A stale snapshot with no authenticated scope: Settings refuses a base
      // write, and the renderer must not bypass that decision via set_zoom.
      settings.replaceProfileOverrides({ values: [['appearance.scale_window',90]] })
      setWindowScale(125)
      expect(settings.get('appearance.scale_window')).toBe(90)
      expect(base).not.toHaveBeenCalled()
      expect(direct).not.toHaveBeenCalled()
      settings.replaceProfileOverrides({values:[]})
      setWindowScale(110)
      expect(base).toHaveBeenCalledWith('appearance.scale_window',110)
      expect(direct).not.toHaveBeenCalled()
    } finally {
      settings.replaceProfileOverrides({values:[]})
      base.mockRestore(); direct.mockRestore()
    }
  })
  it('native ordinary and scoped writes apply only after their successful commits', () => {
    const commands=readFileSync(new URL('../../src-tauri/src/commands.rs',import.meta.url),'utf8')
    const body=commands.slice(commands.indexOf('pub fn set_setting('),commands.indexOf('pub fn offline_state('))
    const commit = body.indexOf('store.set_device_option(&key, &value).map_err(err)?;')
    expect(commit).toBeGreaterThan(-1)
    expect(body.indexOf('crate::zoom::set(&window, "window", percent)')).toBeGreaterThan(commit)
    const store = readFileSync(new URL('../../src-tauri/src/store/mod.rs', import.meta.url), 'utf8')
    const option = store.split('fn set_device_option(')[1].split('pub fn set_setting(')[0]
    expect(option).toContain('self.set_setting(key, value)')
    expect(option).not.toContain('appearance.scale_window')
    const scoped=readFileSync(new URL('../../src-tauri/src/settings_profile.rs',import.meta.url),'utf8').split('pub fn set_profile_v2_preference(')[1].split('pub async fn save_settings_profile_v2(')[0]
    expect(scoped).toContain('if current_token!=scope_token')
    expect(scoped.indexOf('if current_token!=scope_token')).toBeLessThan(scoped.indexOf('overlay::manual_setting'))
    expect(scoped.indexOf('crate::commands::apply_profile_runtime')).toBeGreaterThan(scoped.indexOf('overlay::manual_setting'))
  })
})
