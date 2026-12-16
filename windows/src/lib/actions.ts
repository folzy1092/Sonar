import { invoke } from '@tauri-apps/api/core'
import { isTauri } from './tauri'

// Send only identifiers. Rust validates the vocabulary again before writing.
export function action(message: string) {
  if (isTauri) void invoke('log_frontend', { level: 'action', message }).catch(() => {})
}
