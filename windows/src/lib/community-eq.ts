// Формат каталога версии 1: docs/COMMUNITY_EQ.md. Сохраненная копия — только снимок, не запись EQ.
export const EQ_COMMUNITY_BANDS = 12
export const EQ_COMMUNITY_MAX_DB = 12
export const EQ_COMMUNITY_NAME_LIMIT = 24
const UNSAFE_NAME_CHAR = /[\p{Cc}\p{Cs}\p{Zl}\p{Zp}\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]/u
const PRESET_ID = /^[a-zA-Z0-9_-]{1,128}$/

export interface CommunityEqCopy {
  id: string
  name: string
  gains: number[]
  author_display_name: string
  version: 1
}

export interface CommunityEqPreset extends CommunityEqCopy {
  is_mine: boolean
  created_at: number
}

export interface CommunityEqPage {
  items: CommunityEqPreset[]
  next_before: string | null
}

export interface CommunityEqDraft {
  name: string
  gains: number[]
}

const obj = (r: unknown): r is Record<string, unknown> => typeof r === 'object' && r !== null && !Array.isArray(r)

/** Python str.strip на сервере: Unicode White_Space и U+001C–U+001F, без U+FEFF. */
export const normalizeCommunityEqName = (raw: string) =>
  raw.replace(/^[\p{White_Space}\u001c-\u001f]+|[\p{White_Space}\u001c-\u001f]+$/gu, '').normalize('NFC')

export function communityEqName(raw: string): string | null {
  const name = normalizeCommunityEqName(raw)
  const count = [...name].length
  return count >= 1 && count <= EQ_COMMUNITY_NAME_LIMIT && !UNSAFE_NAME_CHAR.test(name) ? name : null
}

export function validCommunityEqGains(value: unknown): value is number[] {
  return Array.isArray(value) && value.length === EQ_COMMUNITY_BANDS &&
    [...value].every((v) => typeof v === 'number' && Number.isFinite(v) && Math.abs(v) <= EQ_COMMUNITY_MAX_DB)
}

export function parseCommunityEqCopy(raw: unknown): CommunityEqCopy | null {
  if (!obj(raw) || typeof raw.id !== 'string' || !PRESET_ID.test(raw.id) || typeof raw.name !== 'string' ||
      raw.name !== communityEqName(raw.name) || !validCommunityEqGains(raw.gains) || raw.version !== 1 ||
      typeof raw.author_display_name !== 'string') return null
  return { id: raw.id, name: raw.name, gains: [...raw.gains], author_display_name: raw.author_display_name, version: 1 }
}

export function parseCommunityEqPreset(raw: unknown): CommunityEqPreset | null {
  const copy = parseCommunityEqCopy(raw)
  if (!copy || !obj(raw) || typeof raw.is_mine !== 'boolean' || typeof raw.created_at !== 'number' ||
      !Number.isSafeInteger(raw.created_at) || raw.created_at < 0) return null
  return { ...copy, is_mine: raw.is_mine, created_at: raw.created_at }
}

export function parseCommunityEqPage(raw: unknown): CommunityEqPage | null {
  if (!obj(raw) || !Array.isArray(raw.items) || raw.items.length > 24) return null
  const next = raw.next_before
  if (next !== null && (typeof next !== 'string' || next.length === 0 || next.length > 256)) return null
  const items = raw.items.map(parseCommunityEqPreset)
  return items.every((p): p is CommunityEqPreset => p !== null) ? { items, next_before: next } : null
}

export function communityEqPath(before?: string): string {
  return 'community/eq-presets' + (before ? '?limit=24&before=' + encodeURIComponent(before) : '?limit=24')
}

export function communityEqItemPath(id: string): string {
  if (!PRESET_ID.test(id)) throw new Error('bad_eq_preset_id')
  return 'community/eq-presets/' + id
}

/** Один каталог может повторить строку на границе листания; ключ — опубликованный ID, не название. */
export function mergeCommunityEq<T extends CommunityEqCopy>(first: T[], next: T[]): T[] {
  const seen = new Set<string>()
  return [...first, ...next].filter((p) => {
    if (seen.has(p.id)) return false
    seen.add(p.id)
    return true
  })
}

export function communityEqStorageKey(server: string, accountId: string): string | null {
  if (!accountId) return null
  try {
    const { origin, protocol } = new URL(server)
    if (protocol !== 'https:' && protocol !== 'http:') return null
    return 'sonar:community-eq:v1:' + JSON.stringify([origin, accountId])
  } catch {
    return null
  }
}

export function parseCommunityEqSaved(raw: string | null): CommunityEqCopy[] {
  if (!raw) return []
  try {
    const records: unknown = JSON.parse(raw)
    if (!Array.isArray(records)) return []
    return mergeCommunityEq([], records.map(parseCommunityEqCopy).filter((p): p is CommunityEqCopy => p !== null))
  } catch {
    return []
  }
}
