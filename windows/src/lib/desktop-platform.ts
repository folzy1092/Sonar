// У WKWebView на Apple Silicon navigator.platform тоже может быть MacIntel.
// Стиль кнопок окна выбирается отдельно и не определяет системные возможности.
export function desktopPlatform(platform = globalThis.navigator?.platform) {
  return platform?.startsWith('Mac') ? 'macos' as const : 'windows' as const
}
export const isMac = desktopPlatform() === 'macos'
