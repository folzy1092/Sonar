// У сета своя нумерация вхождений. В ранжирование передаётся номер слота,
// а в анализ, профиль, действующую очередь и копию плейлиста — настоящая запись.
import { buildSet, isJump, type SetCurve, type SetInput, type SetResult, type SetRow } from './set-builder'

import { energyTargets, type EnergyEdit, type EnergyTarget } from './set-builder-energy'

type Entry = { ref: string; item_id?: string }

/** Только при действующем ограничении своего плейлиста. Ранг до фильтра, сортировки и выбора. */
export function admittedSlots<T extends Entry>(selected: readonly T[], saved: readonly Entry[]): T[] {
  const allowed = new Map(saved.slice(0, 500).filter(t => t.item_id).map(t => [t.item_id, t.ref]))
  return selected.filter(t => !!t.item_id && allowed.get(t.item_id) === t.ref)
}

/** Проверяем и само вхождение, и его прежний индекс. */
export function anchorFits(before: readonly string[], after: readonly string[], pinned: ReadonlySet<string>): boolean {
  for (const slot of pinned) {
    const index = before.indexOf(slot)
    if (index < 0 || after[index] !== slot) return false
  }
  return true
}

/** Не меняем состав промежутков. При явной пересборке меняем приоритет равных
 * кандидатов внутри каждого промежутка, не переставляем строки без анализа. */
export function gapOrder(
  input: readonly SetInput[], order: readonly string[], pins: ReadonlySet<string>, curve: SetCurve, rebuild: boolean,
  target?: EnergyTarget,
): string[] {
  const byId = new Map(input.map(t => [t.ref, t]))
  const next: string[] = []
  let from = 0
  for (let i = 0; i <= order.length; i++) {
    if (i !== order.length && !pins.has(order[i])) continue
    const group = order.slice(from, i).map(id => byId.get(id)!)
    if (rebuild && group.length > 1) {
      const first = group.findIndex(row => row.bpm !== null && row.loudness !== null)
      if (first !== -1) group.push(...group.splice(first, 1))
    }
    next.push(...buildSet(group, curve, 'chain', target && (j => target(from + j)), i < order.length).rows.map(row => row.ref))
    if (i < order.length) next.push(order[i])
    from = i + 1
  }
  return next
}

/** Восстанавливаем свойства строк и считаем скачки в том числе на стыках промежутков. */
export function rankInOrder(input: readonly SetInput[], order: readonly string[]): SetResult {
  const byId = new Map(input.map(t => [t.ref, t]))
  const rows: SetRow[] = []
  for (const ref of new Set(order)) {
    const item = byId.get(ref)
    if (!item) continue
    const { bpm, loudness, key } = item
    const analyzed = bpm !== null && loudness !== null
    const prev = rows.at(-1)
    const jump = !!(analyzed && prev && prev.bpm !== null && isJump({ bpm:prev.bpm, key:prev.key }, { bpm, key }))
    rows.push({ ref, analyzed, jump, bpm: analyzed ? bpm : null, key: analyzed ? key : null })
  }
  return { rows, jumps: rows.filter(r => r.jump).length, analyzed: rows.filter(r => r.analyzed).length }
}

/** Последний свободный промежуток включает кандидатов за границей предыдущей длины. */
export function energyOrder(input: readonly SetInput[], curve: SetCurve, edit: EnergyEdit, count: number) {
  const { before, pins, points, rebuild } = edit
  const remaining = new Set(input.map(t => t.ref))
  const visible = pins.size || rebuild ? before.filter(id => remaining.delete(id)) : []
  const order = [...visible, ...remaining]
  return gapOrder(input, order, pins, curve, rebuild, energyTargets(input, points, count))
}
