// Тот же файл может играть под двумя ref. Его номер имеет смысл лишь внутри одного ответа.
import { api, type SetFile, type Track } from '../../lib/api'
import { streamExtent } from '../truncated'
import type { BlendAnalysis } from './analysis'
import { decodeAnalysis } from './analysis-cache'

export interface OfflineSlot { track: Track; slot: string }
export interface Replacement extends OfflineSlot { analysis: BlendAnalysis | null; checked: SetFile }

/** Номер файла меняется между проверками. Для замены нужен тот же прямой файл и снимок. */
export function matches(change: Replacement, file?: SetFile | null) {
  return !!file?.direct && !!file.stamp && file.stamp === change.checked.stamp &&
    file.bytes === change.checked.bytes && file.duration_ms === change.track.duration_ms
}
export interface SetReport {
  ready: number
  total: number
  bytes: number
  analyzed: number
  missing: OfflineSlot[]
  offer?: Replacement
}

function full(track: Track, analysis?: BlendAnalysis | null) {
  return !!analysis && analysis.ref === track.ref && streamExtent(track.duration_ms, analysis.durationMs, false) === 'full'
}

export function fileReport(
  rows: readonly OfflineSlot[], files: readonly (SetFile | null)[], found: ReadonlyMap<string, BlendAnalysis | null>,
): SetReport {
  if (files.length !== rows.length) throw new Error('incomplete offline set')
  const seen = new Map<number, number>()
  const missing: OfflineSlot[] = []
  let analyzed = 0
  for (const [i, row] of rows.entries()) {
    if (full(row.track, found.get(row.track.ref))) analyzed++
    const f = files[i]
    if (!f || !Number.isSafeInteger(f.bytes) || f.bytes <= 0 || !Number.isSafeInteger(f.file) || f.file < 0) missing.push(row)
    else seen.set(f.file, f.bytes)
  }
  return {
    total: rows.length, ready: rows.length - missing.length, analyzed, missing,
    bytes: [...seen.values()].reduce((sum, bytes) => sum + bytes, 0),
  }
}

// Другой ref в скрытой части списка может быть жёсткой ссылкой. Читаем
// только индекс и границы файла, страницами, без анализа и добавления в сет.
export async function hiddenFiles(
  original: ReadonlySet<string>, visible: readonly Track[], stamp: string, current: () => boolean,
) {
  const skip = new Set(visible.map(row => row.ref))
  const tail = [...original].filter(ref => !skip.has(ref))
  const seen = new Set<string>()
  for (let i = 0; i < tail.length && current(); i += 100) {
    const refs = tail.slice(i, i + 100)
    const files = await api.offlineSetFiles(refs, stamp)
    if (files.length !== refs.length) throw new Error('incomplete set files')
    for (const file of files) if (file) seen.add(file.identity)
  }
  return seen
}

// Сначала проверенные карты, затем близкая длительность, затем ref. SQLite знает о
// наличии записи, но только decodeAnalysis может подтвердить пригодность самой карты.
export async function replacement(
  missing: OfflineSlot, source: readonly Track[], original: ReadonlySet<string>, stamp: string, current: () => boolean,
  wanted?: { ref: string; durationMs: number; stamp: string; bytes: number },
): Promise<Replacement | undefined> {
  const excluded = [...new Set(source.map(t => t.ref))]
  const duration = Math.max(0, Math.round(missing.track.duration_ms || 0))
  const distance = (track: Track) => Math.abs(track.duration_ms - duration)
  const hidden = await hiddenFiles(original, source, stamp, current)
  let fallback: Replacement | undefined
  let offset = 0
  while (current()) {
    const { rows: batch, next } = await api.offlineSetCandidates(duration, excluded, offset, stamp)
    if (!current()) return
    if (next !== null && (!Number.isSafeInteger(next) || next <= offset)) throw new Error('set cursor')
    if (!batch.length) {
      if (next === null) break
      offset = next
      continue
    }
    const files = await api.offlineSetFiles([...excluded, ...batch.map(c => c.track.ref)], stamp)
    if (!current()) return
    if (files.length !== excluded.length + batch.length) throw new Error('incomplete set candidates')
    const used = new Set(files.slice(0, excluded.length).map(f => f?.file))
    for (const [i, { track, analysis }] of batch.entries()) {
      const f = files[i + excluded.length]
      if (!track.available || !(track.duration_ms > 0) || original.has(track.ref) ||
          !f?.direct || !f.stamp || f.bytes <= 0 || f.duration_ms !== track.duration_ms || used.has(f.file) || hidden.has(f.identity)) continue
      if (wanted && (track.ref !== wanted.ref || track.duration_ms !== wanted.durationMs ||
          f.stamp !== wanted.stamp || f.bytes !== wanted.bytes)) continue
      const a = analysis && decodeAnalysis(track.ref, analysis.version, analysis.data)
      if (full(track, a)) return { slot: missing.slot, track, checked: f, analysis: a ?? null }
      if (!fallback || distance(track) < distance(fallback.track) ||
          (distance(track) === distance(fallback.track) && track.ref < fallback.track.ref)) {
        fallback = { slot: missing.slot, track, checked: f, analysis: null }
      }
      if (!analysis) return fallback
    }
    if (next === null) break
    offset = next
  }
  return current() ? fallback : undefined
}
