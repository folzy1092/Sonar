// Формат текста — docs/LYRICS.md §1 (его же отдаёт Rust: src-tauri/src/lyrics/mod.rs).
export interface Word {
  time: number
  duration: number
  text: string
  isBackground: boolean
  hasSpaceAfter: boolean
}

export interface Line {
  time: number
  duration: number
  text: string
  translation?: string
  agent?: string
  isBackground: boolean
  words?: Word[]
}

export interface Lyrics {
  isSynced: boolean
  source: 'lrclib' | 'netease' | 'genius' | 'server' | 'sonar'
  lines: Line[]
}

/** Снимок SQLite: версия позволяет не применить запоздавшее фоновое событие. */
export interface LyricsSnapshot {
  lyrics: Lyrics | null
  revision: number
}
