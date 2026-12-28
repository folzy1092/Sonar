// У WKWebView на Apple Silicon navigator.platform тоже может быть MacIntel.
// Стиль кнопок окна выбирается отдельно и не определяет системные возможности.
export function desktopPlatform(platform = globalThis.navigator?.platform) {
  return platform?.startsWith('Mac') ? 'macos' as const : 'windows' as const
}
// В Node на macOS тоже есть navigator. Для интерфейса нужна платформа окна WebView.
export const isMac = typeof window !== 'undefined' && desktopPlatform(window.navigator?.platform ?? '') === 'macos'
export const currentDesktop = isMac ? 'macos' as const : 'windows' as const
