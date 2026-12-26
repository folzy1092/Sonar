// Календарная дата — номер дня в григорианском календаре, не время местной
// полуночи. Так два периода одинаковой длины остаются равными и при переходе DST.
export const DAY = 86_400_000
export const SESSION_GAP = 30 * 60_000
export interface Listen {
  id: number
  ref: string
  title: string | null
  artist: string
  artists: string[]
  played_at: number
  listened_ms: number
  original_ms?: number
  excluded?: boolean
}
export interface ListeningPage { rows: Listen[]; through: number; more: boolean }

export async function readHistory(read: (after: number, through?: number) => Promise<ListeningPage>, current: () => boolean) {
  const rows: Listen[] = []
  let through: number | undefined, after = 0
  while (current()) {
    const page = await read(after, through)
    if (!current()) return null
    through ??= page.through
    if (through !== page.through || (page.more && !page.rows.length)) throw new Error('history_page')
    for (const row of page.rows) {
      if (row.id <= after || row.id > through) throw new Error('history_cursor')
      after = row.id
      rows.push(row)
    }
    if (!page.more) return rows
  }
  return null
}

export function dayIn(zone: string) {
  const format = new Intl.DateTimeFormat('en-US', { timeZone: zone, year:'numeric', month:'numeric', day:'numeric' })
  return (ms: number) => {
    const [month, day, year] = format.format(ms).split('/').map(Number)
    return Date.UTC(year, month - 1, day) / DAY
  }
}

export function monthOf(day: number, shift = 0) {
  const date = new Date(day * DAY)
  return Date.UTC(date.getUTCFullYear(), date.getUTCMonth() + shift, 1) / DAY
}

export function calendar(month: number) {
  const start = monthOf(month)
  const length = monthOf(month, 1) - start
  return { start, blank: (new Date(start * DAY).getUTCDay() + 6) % 7,
    days: Array.from({ length }, (_, i) => start + i) }
}

export function credits(row: Listen) {
  const named = row.artists.map(name => name.trim()).filter(Boolean)
  return named.length ? named : [row.artist.trim()].filter(Boolean)
}
export const artistKey = (name: string) => name.normalize('NFC').trim().toLowerCase()

export interface Entry { row: Listen; start: number; end: number; day: number; previous?: number }
export interface Segment { entry: Entry; from: number; to: number; overlap: boolean }
export interface Session { start: number; end: number; ms: number; segments: Segment[] }
export interface Timeline {
  entries: Entry[]
  days: Map<number, Session[]>
  first: Map<string, number>
}

export function timeline(rows: readonly Listen[], zone: string): Timeline {
  const dayAt = dayIn(zone)
  const days = new Map<number, Session[]>()
  const first = new Map<string, number>()
  const previous = new Map<string, number>()
  const entries: Entry[] = []
  for (const row of [...rows].sort((a,b) => a.played_at - b.played_at || a.id - b.id)) {
    const start = row.played_at
    const end = start + row.listened_ms
    if (!Number.isSafeInteger(start) || !Number.isSafeInteger(end) || start < 0 || end <= start || end > 8.64e15) continue
    const day = dayAt(start)
    const entry = { row, start, end, day, previous: previous.get(row.ref) }
    previous.set(row.ref, day)
    for (const artist of credits(row).map(artistKey)) if (!first.has(artist)) first.set(artist, day)
    entries.push(entry)
    // Разбиваем только время. Само прослушивание считается один раз за день старта.
    let from = start
    while (from < end) {
      const local = from === start ? day : dayAt(from)
      let to = end
      if (dayAt(end - 1) !== local) {
        let lo = from
        while (to - lo > 1) {
          const mid = lo + Math.floor((to - lo) / 2)
          if (dayAt(mid) === local) lo = mid
          else to = mid
        }
      }
      const sessions = days.get(local) ?? []
      let session = sessions.at(-1)
      if (!session || from - session.end >= SESSION_GAP) {
        session = { start: from, end: from, ms: 0, segments: [] }
        sessions.push(session)
        days.set(local, sessions)
      }
      session.segments.push({ entry, from, to, overlap: from < session.end })
      session.ms += Math.max(0, to - Math.max(from, session.end))
      session.end = Math.max(to, session.end)
      from = to
    }
  }
  return { entries, days, first }
}

export function period(data: Timeline, end: number, length: number) {
  const start = end - length + 1
  const entries = data.entries.filter(e => e.day >= start && e.day <= end)
  const unique = new Set(entries.map(e => e.row.ref)).size
  const returns = new Map<string, Entry>()
  for (const entry of entries) {
    if (entry.previous !== undefined && entry.day - entry.previous >= 30) returns.set(entry.row.ref, entry)
  }
  let ms = 0
  for (let day = start; day <= end; day++) {
    for (const session of data.days.get(day) ?? []) ms += session.ms
  }
  const newArtists = [...data.first.values()].filter(day => day >= start && day <= end).length
  return {
    start, end, entries, ms, newArtists, count: entries.length, repeats: entries.length - unique,
    diversity: entries.length ? Math.round(100 * unique / entries.length) : null,
    returns: [...returns.values()].sort((a,b) => b.start - a.start),
  }
}
