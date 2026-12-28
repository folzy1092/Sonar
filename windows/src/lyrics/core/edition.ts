import type { Lyrics } from './types'

export const reasons = {
  duration: 'Другая длительность',
  version: 'Другая версия трека',
  plain: 'Нет синхронизации со словами',
  late: 'Слова выходят за конец трека',
} as const

export interface Edition {
  title: string
  duration: number | null
  warnings: (keyof typeof reasons)[]
  lyrics: Lyrics
}

function key(owner: string, ref: string) {
  return 'sonar.lyrics.edition.1.' + JSON.stringify([owner, ref])
}

// Отдельный выбор, исходный ответ и перевод по ref остаются в базе нетронутыми.
export function readEdition(owner: string | null, ref: string): Edition | null {
  if (!owner) return null
  try {
    const raw = localStorage.getItem(key(owner, ref))
    if (!raw || raw.length > 256 * 1024) return null
    const e: Edition = JSON.parse(raw)
    if (typeof e?.title !== 'string' || !(e.duration === null || Number.isFinite(e.duration)) ||
        !Array.isArray(e.warnings) || !e.warnings.every(r => Object.hasOwn(reasons, r)) ||
        e.lyrics?.source !== 'lrclib' || typeof e.lyrics.isSynced !== 'boolean') return null
    const lines = e.lyrics.lines
    const valid = (x: { time:number; duration:number; text:string }) =>
      x && Number.isFinite(x.time) && Number.isFinite(x.duration) && typeof x.text === 'string'
    if (!Array.isArray(lines) || !lines.length || !lines.every(l => valid(l) &&
        (l.words === undefined || (Array.isArray(l.words) && l.words.every(valid))))) return null
    return e
  } catch { return null }
}

export function saveEdition(owner: string, ref: string, edition: Edition | null): boolean {
  try {
    if (edition) {
      const raw = JSON.stringify(edition)
      if (raw.length > 256 * 1024) return false
      localStorage.setItem(key(owner, ref), raw)
    } else localStorage.removeItem(key(owner, ref))
    return true
  } catch { return false }
}
