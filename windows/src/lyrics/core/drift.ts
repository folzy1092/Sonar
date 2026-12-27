import type { Lyrics } from './types'

export interface Mark { line: number; at: number }
export type Alignment = [Mark, Mark]

// Метки — секунды исходной строки и позиции именно в записи, независимо от скорости плеера.
export function fit(text: Lyrics, marks: Alignment) {
  const [a, b] = marks
  if (!text.isSynced || !a || !b || !Number.isInteger(a.line) || !Number.isInteger(b.line)) return null
  const first = text.lines[a.line]?.time
  const last = text.lines[b.line]?.time
  if (!(last - first >= 5 && a.at >= 0 && b.at > a.at) ||
      !Number.isFinite(a.at) || !Number.isFinite(b.at)) return null
  const rate = (b.at - a.at) / (last - first)
  if (!(rate >= 0.8 && rate <= 1.2)) return null
  return (time: number) => Math.max(0, a.at + rate * (time - first))
}

export function align(text: Lyrics, marks: Alignment | null): Lyrics {
  const convert = marks && fit(text, marks)
  if (!convert) return text
  const adjust = <T extends { time: number; duration: number }>(item: T) => {
    const time = convert(item.time)
    return { ...item, time, duration: Math.max(0, convert(item.time + item.duration) - time) }
  }
  return { ...text, lines: text.lines.map(row => ({ ...adjust(row), words: row.words?.map(adjust) })) }
}

export function alignmentKey(owner: string | null, ref: string | null, text: Lyrics | null) {
  if (!owner || !ref || !text?.isSynced) return null
  // Не сохраняем строки и не переносим правку на другую разметку той же песни.
  let stamp = 0
  for (const line of text.lines) {
    const part = line.time + ':' + line.text
    for (let i = 0; i < part.length; i++) stamp = (Math.imul(31, stamp) + part.charCodeAt(i)) | 0
  }
  return 'lyrics.drift.v1.' + JSON.stringify([owner, ref, text.source, text.lines.length, stamp])
}

export function readAlignment(key: string | null): Alignment | null {
  if (!key) return null
  try {
    const pair = JSON.parse(localStorage.getItem(key) ?? 'null')
    return Array.isArray(pair) && pair.length === 2 ? pair as Alignment : null
  } catch { return null }
}

export function writeAlignment(key: string | null, marks: Alignment | null): boolean {
  if (!key) return false
  try {
    if (marks) localStorage.setItem(key, JSON.stringify(marks))
    else localStorage.removeItem(key)
    return true
  } catch { return false }
}
