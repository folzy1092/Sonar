// Новые строки после «Обновить» (docs/COMMUNITY.md Э9): старый список остаётся на месте, а строки, которых не было,
// появляются каскадом. Остальные строки не мигают — переход у них нулевой.
import type { TransitionConfig } from 'svelte/transition'
import { rise, stagger } from './motion'

/** Ключи, которых не было до обновления, → их порядковый номер среди новых (для задержки каскада). */
export function addedKeys(before: Iterable<string>, after: Iterable<string>): Map<string, number> {
  const old = new Set(before)
  const out = new Map<string, number>()
  for (const key of after) if (!old.has(key) && !out.has(key)) out.set(key, out.size)
  return out
}

/** `in:freshIn={{ fresh, key }}` у строки keyed-списка: новая после обновления — встаёт снизу каскадом, остальные — без перехода. */
export function freshIn(node: Element, { fresh, key }: { fresh: ReadonlyMap<string, number>; key: string }): TransitionConfig {
  const at = fresh.get(key)
  if (at === undefined) return { duration: 0 }
  return rise(node, { delay: stagger(at) })
}
