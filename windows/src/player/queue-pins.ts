// Порядок свободных строк не зависит от длины очереди или от выданных при запуске id.
// Идентификатор для сортировки одинаков на устройствах: FNV-1a от UTF-8 «ref#номер копии».
const encode = new TextEncoder()
export function stableRank(ref: string, occurrence: number) {
  let rank = 2166136261
  for (const byte of encode.encode(ref + '#' + occurrence)) rank = Math.imul(rank ^ byte, 16777619)
  return rank >>> 0
}

/** Текущая, уже принятая вторая дека и закрепления в порядке текущей очереди.
 * В обычном режиме возвращаем исходный порядок свободных строк. */
export function orderWithPins(tracks: readonly { ref: string }[], current: number, front: readonly number[], shuffle: boolean) {
  const fixed = new Set(front)
  fixed.delete(current)
  const rest = tracks.map((_, i) => i).filter(i => i !== current && !fixed.has(i))
  if (!shuffle) {
    const pos = rest.filter(i => i < current).length
    return { order: [...rest.slice(0,pos), current, ...fixed, ...rest.slice(pos)], pos }
  }
  const counts = new Map<string, number>()
  const ranks = tracks.map(({ ref }) => {
    const copy = counts.get(ref) ?? 0
    counts.set(ref, copy + 1)
    return stableRank(ref, copy)
  })
  rest.sort((a, b) => ranks[a] - ranks[b] || a - b)
  return { order: [current, ...fixed, ...rest], pos: 0 }
}
