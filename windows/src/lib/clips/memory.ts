// Device-only decisions for a recording. Persist the returned ID state in existing local settings, not cloud sync.
// No titles, channels, API responses, provider credentials, local file paths or account identifiers are stored.
import { validId, isShareService } from '../share-link'

const DAY = 86_400_000
const CHOICE_TTL = 30 * DAY, REJECT_TTL = 30 * DAY, UNAVAILABLE_TTL = DAY
const MAX_RECORDINGS = 200, MAX_IDS = 16
type Stamp = [id: string, expiresAt: number]
interface Entry { ref: string; selected?: Stamp; skipped: Stamp[]; blocked: Stamp[] }
export type ClipMemory = { v: 1; entries: Entry[] }
const empty = (): ClipMemory => ({ v: 1, entries: [] })
function cleanRef(ref: string) {
  const [service, id, ...extra] = ref.split(':')
  return !extra.length && isShareService(service) && validId(service, id)
}
const stamp = (value: unknown, now: number): value is Stamp => Array.isArray(value) && value.length === 2 &&
  validId('yt', value[0]) && Number.isSafeInteger(value[1]) && value[1] > now && value[1] <= now + CHOICE_TTL
function stamps(value: unknown, now: number): Stamp[] {
  return Array.isArray(value) ? value.filter(v => stamp(v, now)).slice(0, MAX_IDS) : []
}

/** Parse/bound existing settings. Refuse unknown schemas, expired IDs and entries that are not public service refs. */
export function readClipMemory(raw: unknown, now = Date.now()): ClipMemory {
  if (!raw || typeof raw !== 'object' || !('v' in raw) || raw.v !== 1 || !('entries' in raw) || !Array.isArray(raw.entries)) return empty()
  const entries: Entry[] = [], seen = new Set<string>()
  for (const e of raw.entries.slice(0, MAX_RECORDINGS)) {
    if (!e || typeof e !== 'object' || typeof e.ref !== 'string' || !cleanRef(e.ref) || seen.has(e.ref)) continue
    const selected = stamp(e.selected, now) ? e.selected : undefined
    const skipped = stamps(e.skipped, now), blocked = stamps(e.blocked, now)
    if (!selected && !skipped.length && !blocked.length) continue
    seen.add(e.ref); entries.push({ ref: e.ref, ...(selected ? { selected } : {}), skipped, blocked })
  }
  return { v: 1, entries }
}

export function clipChoices(raw: unknown, ref: string, now = Date.now()) {
  const e = readClipMemory(raw, now).entries.find(row => row.ref === ref)
  const excluded = new Set([...(e?.skipped ?? []), ...(e?.blocked ?? [])].map(s => s[0]))
  const id = e?.selected?.[0]
  return { selected: id && !excluded.has(id) ? id : undefined, excluded }
}

export function rememberClip(raw: unknown, ref: string, id: string, action: 'choose' | 'reject' | 'unavailable', now = Date.now()): ClipMemory {
  const memory = readClipMemory(raw, now)
  if (!cleanRef(ref) || !validId('yt', id)) return memory
  const old = memory.entries.find(e => e.ref === ref)
  const entry: Entry = { ref, ...(old?.selected ? { selected: old.selected } : {}),
    skipped: (old?.skipped ?? []).filter(s => s[0] !== id), blocked: (old?.blocked ?? []).filter(s => s[0] !== id) }
  if (action === 'choose') entry.selected = [id, now + CHOICE_TTL]
  else {
    if (entry.selected?.[0] === id) delete entry.selected
    if (action === 'reject') entry.skipped.unshift([id, now + REJECT_TTL])
    else {
      const wasRejected = old?.skipped.find(s => s[0] === id)
      if (wasRejected) entry.skipped.unshift(wasRejected)
      entry.blocked.unshift([id, now + UNAVAILABLE_TTL])
    }
  }
  entry.skipped.length = Math.min(entry.skipped.length, MAX_IDS)
  entry.blocked.length = Math.min(entry.blocked.length, MAX_IDS)
  return { v: 1, entries: [entry, ...memory.entries.filter(e => e.ref !== ref)].slice(0, MAX_RECORDINGS) }
}
