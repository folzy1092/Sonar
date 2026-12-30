import { sameCatalogSource } from './catalog-external'
import type { Track } from './api'
import { IMPORT_PAGE, type ImportHead, type ImportState, type ImportStep } from './import'

export type SavedRow = [ImportStep, Track | null]
export type Draft = { id: string; head: ImportHead; tracks: Track[]; rows: SavedRow[] }
export type Checkpoint =
  | { kind: 'read'; link: string }
  | { kind: 'begin'; link: string; id: string; head: ImportHead; tracks: readonly Track[] }
  | { kind: 'page'; id: string; rows: SavedRow[] }
  | { kind: 'clear'; id: string }

// URL обложки может смениться у той же записи. Для подбора важны версия, текст и длительность.
function same(a: Track, b: Track) {
  return a.ref === b.ref && a.title === b.title && a.artist === b.artist &&
    a.explicit === b.explicit && a.duration_ms === b.duration_ms && a.available === b.available
}

export function restoreImport(draft: Draft, head: ImportHead, tracks: Track[]) {
  const steps: (ImportStep | null)[] = tracks.map(() => null)
  const manual: Record<number, Track> = {}
  const rows = new Map(draft.rows.map(([step, choice]) => [step.index, {step, choice}]))
  // С первой изменившейся страницы пересчитываем весь хвост, даже при совпадении отдельных ref.
  // Готовая страница за незавершённой тоже остаётся на диске, но в план не попадает.
  let boundary = 0
  if (sameCatalogSource(head.source,draft.head.source)) {
    while (boundary < tracks.length) {
      const end = Math.min(tracks.length, boundary + IMPORT_PAGE)
      if (end !== Math.min(draft.tracks.length, boundary + IMPORT_PAGE)) break
      let i = boundary
      while (i < end && rows.has(i) && same(tracks[i], draft.tracks[i])) i++
      if (i !== end) {
        // Остановка между страницами не отменяет отдельное решение пользователя.
        for (let j = boundary; j < end; j++) {
          const saved = rows.get(j)
          if (saved?.choice && same(tracks[j], draft.tracks[j])) {
            steps[j] = saved.step
            manual[j] = saved.choice
          }
        }
        break
      }
      for (let j = boundary; j < end; j++) {
        const {step, choice} = rows.get(j)!
        steps[j] = step.status === 'kept' ? { ...step, track: tracks[j] } : step
        if (choice) manual[j] = choice
      }
      boundary = end
    }
  }
  const changed = !sameCatalogSource(head.source,draft.head.source) || draft.tracks.length !== tracks.length ||
    head.total !== draft.head.total || tracks.some((track, i) => !same(track, draft.tracks[i]))
  const state: ImportState = { head, tracks, steps, manual }
  return { state, changed }
}
