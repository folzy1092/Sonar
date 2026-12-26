// Уточнения хранятся только в этом приложении. Ни исходных ссылок, ни имён в хранилище нет.
// Метка сессии разрешает работу с ним, но сама непригодна как ключ после перезапуска.
import { account } from '../../lib/account.svelte'
import { importScopeEpoch } from '../../lib/import-scope'
import { captureLibraryScope, onLibraryScopeChange } from '../../lib/library-scope'
import { privateSession } from '../../lib/private-session.svelte'
import { settings } from '../../lib/settings.svelte'
import type { BlendAnalysis } from './analysis'
import { ISSUES, type Issue, type PairBinding, type PairNote } from './pair-feedback'

const LIMIT = 256
type Shelf = { key: string; current: () => boolean; rows: Map<string, PairNote> }

function owner() {
  const id = account.user?.id
  return account.signedIn && id && account.server && settings.loaded && !settings.loadFailed &&
      settings.verifiedProfileStamp() && !privateSession.active ? JSON.stringify([account.server, id]) : null
}

async function digest(value: unknown) {
  // Сохранённый профиль может вернуться из SQLite с другим порядком полей.
  const bytes = new TextEncoder().encode(JSON.stringify(value, (_, v) =>
    !v || typeof v !== 'object' || Array.isArray(v) ? v :
      Object.fromEntries(Object.keys(v).sort().map(key => [key, v[key]]))))
  const id = await crypto.subtle.digest('SHA-256', bytes)
  return Array.from(new Uint8Array(id), b => b.toString(16).padStart(2, '0')).join('')
}

function read(key: string) {
  const map = new Map<string, PairNote>()
  const raw = localStorage.getItem(key)
  if (!raw || raw.length > 65_536) return map
  let rows: unknown
  try { rows = JSON.parse(raw) } catch { return map }
  if (!Array.isArray(rows)) return map
  for (const item of rows.slice(-LIMIT)) {
    if (!Array.isArray(item)) continue
    const [id, reason, outMs, inMs] = item
    if (typeof id === 'string' && /^[0-9a-f]{64}$/.test(id) && ISSUES.includes(reason) &&
        [outMs, inMs].every(n => Number.isFinite(n) && n >= 0)) map.set(id, { reason, outMs, inMs })
  }
  return map
}

class PairNotes {
  private shelf = $state.raw<Shelf | null>(null)
  private revision = $state(0)

  constructor() {
    onLibraryScopeChange(() => { this.shelf = null })
  }

  get version() {
    return [this.revision, importScopeEpoch(), privateSession.mark(), !!owner()].join('.')
  }

  get active() {
    return this.shelf?.current() ? this.shelf : null
  }

  async open() {
    const existing = this.active
    if (existing) return existing
    const identity = owner()
    if (!identity) return null
    const scope = captureLibraryScope(), privacy = privateSession.mark(), stamp = settings.verifiedProfileStamp()
    const current = () => scope() && privateSession.publicSince(privacy) &&
      settings.verifiedProfileStamp() === stamp && owner() === identity
    try {
      const key = 'sonar.blend-notes.v1.' + await digest(identity)
      if (!current()) return null
      if (!this.active) this.shelf = { key, current, rows: read(key) }
      return this.active
    } catch { return null }
  }

  async bind(a: BlendAnalysis, b: BlendAnalysis): Promise<PairBinding | undefined> {
    const shelf = await this.open()
    if (!shelf) return
    // Порядок, ref, версия и весь рассчитанный профиль обеих записей входят в отпечаток.
    const key = await digest([shelf.key, a, b])
    const current = () => shelf === this.active
    if (current()) return { key, current, note: shelf.rows.get(key) }
  }

  note(binding: PairBinding) {
    void this.revision
    return binding.current() ? this.active?.rows.get(binding.key) : undefined
  }

  save(binding: PairBinding, plan: { inMs: number; outMs: number }, reason: Issue | null) {
    const shelf = this.active
    if (!shelf || !binding.current() || !/^[0-9a-f]{64}$/.test(binding.key)) return false
    if (reason !== null && (!ISSUES.includes(reason) ||
        ![plan.inMs, plan.outMs].every(ms => Number.isFinite(ms) && ms >= 0))) return false
    try {
      const rows = read(shelf.key)
      rows.delete(binding.key)
      if (reason) rows.set(binding.key, { reason, outMs: plan.outMs, inMs: plan.inMs })
      if (rows.size > LIMIT) rows.delete(rows.keys().next().value!)
      if (rows.size) localStorage.setItem(shelf.key, JSON.stringify([...rows].map(([k, n]) => [k, n.reason, n.outMs, n.inMs])))
      else localStorage.removeItem(shelf.key)
      shelf.rows = rows
      this.revision++
      return true
    } catch { return false }
  }

  get count() {
    void this.revision
    return this.active?.rows.size ?? 0
  }

  clear(shelf: Shelf) {
    if (shelf !== this.active) return false
    try {
      localStorage.removeItem(shelf.key)
      shelf.rows.clear()
      this.revision++
      return true
    } catch { return false }
  }
}

export const pairNotes = new PairNotes()
