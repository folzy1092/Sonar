// Обёртки над окном Tauri. В обычном браузере (npm run dev без Tauri) — тихие заглушки.
import { isMac } from './desktop-platform'
import { getCurrentWindow } from '@tauri-apps/api/window'

export const isTauri = typeof window !== 'undefined' && '__TAURI_INTERNALS__' in window

const win = () => (isTauri ? getCurrentWindow() : null)

export const minimizeWindow = () => win()?.minimize()
export async function toggleMaximizeWindow() {
  const window = win()
  if (!window) return
  if (isMac) return window.setFullscreen(!await window.isFullscreen())
  return window.toggleMaximize()
}
export const closeWindow = () => win()?.close()
export const isWindowMaximized = async () => (await (isMac ? win()?.isFullscreen() : win()?.isMaximized())) ?? false

export function onWindowResized(cb: () => void): () => void {
  const w = win()
  if (!w) return () => {}
  const unlisten = w.onResized(cb)
  return () => void unlisten.then((fn) => fn())
}
