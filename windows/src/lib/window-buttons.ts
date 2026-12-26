// Windows application: legacy auto means Windows, unless the user explicitly chose macOS.
export type WindowButtons = 'auto' | 'windows' | 'macos'

export function windowButtonsLook(setting: WindowButtons, _platform?: string): 'windows' | 'macos' {
  return setting === 'macos' ? 'macos' : 'windows'
}
