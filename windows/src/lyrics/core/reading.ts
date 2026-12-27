import type { Line } from './types'

function normalized(text: string) {
  return text.normalize('NFC').toLowerCase().replace(/ё/g, 'е').replace(/\s+/gu, ' ').trim()
}

/** Ищем только в видимых слоях. Повторы храним по номерам строк, не по словам. */
export function lineMatches(lines: Line[], query: string, ...layers: (readonly (string | null)[] | null)[]) {
  const key = normalized(query)
  if (!key) return []
  return lines.flatMap((line, i) => line.text && [line.text, ...layers.map(layer => layer?.[i])]
    .some(text => text && normalized(text).includes(key)) ? [i] : [])
}

export type LineSelection = { anchor: number; end?: number }
export function selectLine(selection: LineSelection | null, index: number): LineSelection {
  return !selection || selection.end !== undefined ? { anchor: index } : { ...selection, end: index }
}

export function includesLine(selection: LineSelection | null, i: number) {
  if (!selection) return false
  const { anchor, end = anchor } = selection
  return i >= Math.min(anchor, end) && i <= Math.max(anchor, end)
}

/** Время звука в мс. Одновременные голоса не обрывают строку. */
export function lineRange(lines: Line[], selection: LineSelection | null, offset: number, durationMs: number) {
  if (!selection || !Number.isFinite(durationMs) || durationMs <= 0) return null
  const { anchor, end = anchor } = selection
  const first = lines[Math.min(anchor, end)]
  const lastIndex = Math.max(anchor, end)
  const last = lines[lastIndex]
  if (!first?.text || !last?.text) return null
  const next = lines.slice(lastIndex + 1).find(l => l.time > last.time)
  const startMs = Math.max(0, Math.round((first.time - offset) * 1000))
  const until = next?.time ?? (last.duration > 0 ? last.time + last.duration : Infinity)
  const endMs = Math.min(durationMs, Math.round((until - offset) * 1000))
  if (!Number.isFinite(startMs) || !Number.isFinite(endMs) || endMs - startMs < 100) return null
  return { startMs, endMs }
}
