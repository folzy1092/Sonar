// В пределах сета «Следующим» переносит существующее свободное вхождение.
// История, уже добавленные вручную повторы и похожие автоплея независимы.
export function partyNext<T extends { ref: string }>(
  tracks: readonly T[], order: readonly number[], pos: number, manual: ReadonlySet<number>,
  auto: ReadonlySet<number>, request: readonly T[], accepted: boolean,
  key: (row: T) => string = row => row.ref,
) {
  const head = order[pos + 1]
  const hold = accepted && head !== undefined
  const at = pos + (hold ? 2 : 1)
  const free = new Map<string, number[]>()
  for (let k = order.length - 1; k >= at; --k) {
    const i = order[k]
    if (manual.has(i) || auto.has(i)) continue
    const ref = key(tracks[i])
    const slots = free.get(ref) ?? []
    slots.push(i)
    free.set(ref, slots)
  }
  const selected: number[] = []
  const added: T[] = []
  const marked = new Set(manual)
  const taken = new Set<number>()
  for (const [k, track] of request.entries()) {
    // B уже загружается или звучит и ещё не стал текущим. Не перезапускаем его.
    if (!k && hold && key(tracks[head]) === key(track) && !manual.has(head)) {
      marked.add(head)
      continue
    }
    const slot = free.get(key(track))?.pop()
    const index = slot ?? tracks.length + added.length
    if (slot === undefined) added.push(track)
    else taken.add(slot)
    marked.add(index)
    selected.push(index)
  }
  return { added, marked, order: [...order.slice(0, at), ...selected, ...order.slice(at).filter(i => !taken.has(i))] }
}
