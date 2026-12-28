/** При первом запуске используем стиль системы. Сохранённый выбор имеет приоритет. */
export function defaultWindowButtons(platform = globalThis.navigator?.platform): 'windows' | 'macos' {
  return platform?.startsWith('Mac') ? 'macos' : 'windows'
}

export type WindowButtons = 'auto' | 'windows' | 'macos'

export function windowButtonsLook(setting: WindowButtons, _platform?: string): 'windows' | 'macos' {
  return setting === 'macos' ? 'macos' : 'windows'
}
