import { artistKey, DAY, type Entry, type Listen, type Timeline, type period } from './listening-history'

export type ListeningPeriod = ReturnType<typeof period>
export interface ListeningEdit {
  id: number
  ref: string
  played_at: number
  expected_ms: number
  expected_excluded: boolean
  listened_ms: number
  excluded: boolean
}

export function correction(row: Listen, seconds: number | undefined, excluded: boolean, now: number): ListeningEdit | null {
  const ms = Math.round((seconds ?? 0) * 1000)
  if (!Number.isSafeInteger(ms) || ms < 1 || ms > Math.max(row.original_ms ?? row.listened_ms, now - row.played_at)) return null
  return {
    id: row.id, ref: row.ref, played_at: row.played_at, expected_ms: row.listened_ms,
    expected_excluded: !!row.excluded, listened_ms: ms, excluded,
  }
}

/** В графе только явные совместные кредиты. Не делим названия групп по запятой или амперсанду.
 * Повторные прослушивания не увеличивают количество общих треков. */
interface ArtistNode { key: string; name: string; tracks: Map<string, Listen> }
export function collaborators(entries: Entry[]): ArtistNode[] {
  const nodes = new Map<string, ArtistNode>()
  for (const { row } of entries) {
    const names = new Map(row.artists.map(a => [artistKey(a), a.trim()]))
    names.delete('')
    if (names.size < 2) continue
    for (const [key,name] of names) {
      const node = nodes.get(key) ?? { key, name, tracks: new Map<string,Listen>() }
      node.tracks.set(row.ref,row)
      nodes.set(key,node)
    }
  }
  return [...nodes.values()].sort((a,b) => b.tracks.size - a.tracks.size || a.name.localeCompare(b.name))
}

export function links(nodes: ArtistNode[], focus?: ArtistNode) {
  if (!focus) return []
  return nodes.flatMap(node => {
    if (node === focus) return []
    const shared = [...node.tracks.values()].filter(row => focus.tracks.has(row.ref))
    return shared.length ? [{ key:node.key, name:node.name, shared }] : []
  }).sort((a,b) => b.shared.length - a.shared.length || a.name.localeCompare(b.name))
}

export function highlights(data: Timeline, span: ListeningPeriod) {
  let busiest: { day: number; ms: number } | undefined
  for (let day = span.start; day <= span.end; day++) {
    const ms = data.days.get(day)?.reduce((sum,s) => sum+s.ms,0)
    if (ms && (!busiest || busiest.ms < ms)) busiest = { day, ms }
  }
  const counts = new Map<string, { row: Listen; plays: number }>()
  for (const {row} of span.entries) {
    const item = counts.get(row.ref) ?? { row, plays:0 }
    item.plays++
    counts.set(row.ref,item)
  }
  const top = [...counts.values()].sort((a,b) => b.plays-a.plays).at(0)
  return { busiest, top }
}

const date = (day: number) => new Date(day * DAY).toISOString().slice(0,10)

export function listeningExport(span: ListeningPeriod, timeZone: string, language: string,
  names: boolean, times: boolean, translate: (s:string)=>string) {
  const columns = {
    day: translate('Календарь'), listened_ms: translate('Длительность') + ' (ms)',
    ...(names ? { title:translate('Название трека'), artist:translate('Артист') } : {}),
    ...(times ? { started_at:translate('Точное время начала') + ' (UTC)' } : {}),
  }
  return {
    schema:'sonar.listening.v1', language, timeZone, from:date(span.start), through:date(span.end),
    columns,
    // Белый список полей. Никаких ref локальных файлов, пути, пользователя, источника или флагов правки.
    rows:span.entries.map(({row,start,day}) => ({
      day:date(day), listened_ms:row.listened_ms,
      ...(names ? { title:row.title, artist:row.artist || row.artists.join(', ') } : {}),
      ...(times ? { started_at:new Date(start).toISOString() } : {}),
    })),
  }
}
