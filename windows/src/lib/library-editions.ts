import type { ListTrack } from './api'

const version = /(?:^|[\s,./-])(?:remix|rmx|mix|edit|live|acoustic|unplugged|instrumental|demo|remaster(?:ed)?|radio edit|sped up|slowed|reverb|karaoke|ремикс|акустика|лайв|инструментал|концертная версия|версия|демо)(?:$|[\s,./-])/iu
const suffix = /(?:\s*\(([^()]+)\)|\s*\[([^\[\]]+)\]|\s+[–—-]\s+(.+))$/u
const normalized = (s: string) => s.normalize('NFKC').toLowerCase().replace(/ё/g, 'е').replace(/\s+/g, ' ').trim()

/** Снимаем только подписанный суффикс версии. Числа, части и имена исполнителей остаются значимыми. */
export function workTitle(title: string) {
  let name = title.trim()
  while (name) {
    const match = suffix.exec(name)
    if (!match || !version.test(match[1] ?? match[2] ?? match[3]) || !match.index) break
    name = name.slice(0,match.index).trim()
  }
  return name
}

export function editionPair(a: string, b: string) {
  return JSON.stringify(a < b ? [a,b] : [b,a])
}

export interface WorkGroup { title: string; items: ListTrack[] }

/** По одному представителю записи в исходном порядке. Неподходящая пара не объединяется через третью. */
export function workGroups(items: readonly ListTrack[], separate: ReadonlySet<string>) {
  const source = new Map<string,ListTrack>()
  const groups = new Map<string,WorkGroup[]>()
  const blocked = new Map<string,Set<string>>()
  const detached: [ListTrack,ListTrack][] = []
  for (const row of items) if (!source.has(row.ref)) source.set(row.ref,row)
  for (const key of separate) {
    try {
      const ids = JSON.parse(key)
      if (!Array.isArray(ids) || ids.length !== 2) continue
      const a = source.get(ids[0]), b = source.get(ids[1])
      if (!a || !b || a === b) continue
      detached.push([a,b])
      for (const [x,y] of [[a,b],[b,a]]) {
        if (!blocked.has(x.ref)) blocked.set(x.ref,new Set())
        blocked.get(x.ref)!.add(y.ref)
      }
    } catch { /* Неполная локальная запись. */ }
  }
  for (const row of source.values()) {
    const title = workTitle(row.title)
    const artist = normalized(row.artist)
    if (!artist || !title) continue
    const key = JSON.stringify([artist, normalized(title)])
    let bucket = groups.get(key)
    if (!bucket) groups.set(key,bucket=[])
    const excluded = blocked.get(row.ref)
    let group = bucket.find(g => !excluded || g.items.every(other => !excluded.has(other.ref)))
    if (!group) bucket.push(group = {title, items:[]})
    group.items.push(row)
  }
  return { groups:[...groups.values()].flat().filter(g=>g.items.length>1), detached }
}

export function readSeparations(key: string | null) {
  if (!key) return new Set<string>()
  try {
    const data = JSON.parse(localStorage.getItem(key) ?? '[]')
    if (Array.isArray(data)) return new Set<string>(data.filter(id => typeof id === 'string'))
  } catch { /* Хранилище недоступно. */ }
  return new Set<string>()
}
