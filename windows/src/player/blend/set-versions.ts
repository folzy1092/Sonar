import type { ListTrack, Track } from '../../lib/api'
import { BLEND_KINDS } from './planner'
import { SET_CURVES, type SetCurve } from './set-builder'
import type { SetEnergy } from './set-builder-energy'
import type { SetLength, SetPoint, TimedSet } from './set-builder-time'

// Снимок не содержит адресов потока, путей к файлам или настроек профиля.
export function setSource(tracks: readonly Track[]) {
  return tracks.map(t => ({
    itemId: (t as Partial<ListTrack>).item_id ?? null,
    ref: t.ref, title: t.title, artist: t.artist, durationMs: t.duration_ms, available: t.available,
  }))
}

export interface SetVersion {
  v: 1
  id: string
  createdMs: number
  undo: boolean
  source: ReturnType<typeof setSource>
  order: number[]
  pins: number[]
  baseOrder?: number[]
  basePins: number[]
  curve: SetCurve
  minutes: SetLength
  estimateMs?: number
  energy: SetEnergy | null
  replacement?: { slot: number; ref: string; durationMs: number; bytes: number; stamp: string }
  transitions: SetPoint[]
}

const finite = (ms: number) => Number.isFinite(ms) && ms >= 0
export function checkedVersion(x: SetVersion) {
  const n = x.source.length
  function slots(ids: number[]) {
    return Array.isArray(ids) && ids.length <= n && new Set(ids).size === ids.length &&
      ids.every(i => Number.isInteger(i) && i >= 0 && i < n)
  }
  const r = x.replacement
  if (x.v !== 1 || typeof x.id !== 'string' || !x.id || !Number.isSafeInteger(x.createdMs) ||
      !Array.isArray(x.source) || !n || n > 100 || !SET_CURVES.includes(x.curve) || ![0,20,45,90].includes(x.minutes) ||
      !x.source.every(t => typeof t.ref === 'string' && typeof t.title === 'string' && typeof t.artist === 'string' &&
        finite(t.durationMs) && typeof t.available === 'boolean' && (t.itemId === null || typeof t.itemId === 'string')) ||
      (x.estimateMs !== undefined && !finite(x.estimateMs)) ||
      !slots(x.order) || !x.order.length || !slots(x.pins) || x.pins.some(i => !x.order.includes(i)) ||
      !slots(x.basePins) || (x.baseOrder !== undefined && !slots(x.baseOrder)) ||
      (x.energy !== null && (!Array.isArray(x.energy) || x.energy.length !== 3 || x.energy.some(p => !finite(p) || p > 100 || p % 5 !== 0))) ||
      (r !== undefined && (!x.order.includes(r.slot) || typeof r.ref !== 'string' || !finite(r.durationMs) ||
        typeof r.stamp !== 'string' || !r.stamp || !Number.isSafeInteger(r.bytes) || r.bytes < 1)) ||
      !Array.isArray(x.transitions) || x.transitions.length !== x.order.length - 1 ||
      x.transitions.some((p, i) => p.from !== x.order[i] || p.to !== x.order[i+1] ||
        (p.kind !== 'unknown' && (!(p.kind === 'crossfade' || BLEND_KINDS.includes(p.kind)) ||
          !finite(p.outMs) || !finite(p.inMs) || !finite(p.overlapMs))))) throw new Error('invalid set')
  return x
}

export function versionPoints(order: number[], forecast: TimedSet | null): SetPoint[] {
  return order.slice(1).map((to, i) => {
    const from = order[i]
    const match = forecast?.points.find(p => p.from === String(from) && p.to === String(to))
    return match ? { ...match, from, to } : { from, to, kind: 'unknown' }
  })
}

export function sameSource(version: SetVersion, tracks: readonly Track[]) {
  return JSON.stringify(version.source) === JSON.stringify(setSource(tracks))
}

export function versionKey(server: string, owner: string | null, source: string) {
  return owner ? 'sonar.set.v1.' + JSON.stringify([server, owner, source]) : null
}

// Черновик записывается до изменения редактора. При ошибке чтения или нехватке
// места оставляем предыдущие версии и текущий сет на месте.
export function readVersions(key: string) {
  const raw = localStorage.getItem(key)
  const versions: SetVersion[] = raw === null ? [] : JSON.parse(raw)
  return versions.map(checkedVersion)
}

export function writeVersion(key: string, version: SetVersion) {
  const next = [checkedVersion(version), ...readVersions(key)]
  localStorage.setItem(key, JSON.stringify(next))
  return next
}
