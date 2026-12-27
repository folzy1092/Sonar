// В карту попадает только переход, в котором плеер уже принял дек B.
// Обычная очередь и история прослушиваний от этой карты не зависят.
import type { Track } from '../../lib/api'
import { restoreOrigins, saveOrigins, validOrigins, type SavedOrigin } from '../playlist-queue'
import { BLEND_KINDS } from './planner'
import type { PreviewChoice } from './preview'

export const BUILT_SET = 'set:builder'
const MAX_SAVED = 256
type Song = Pick<Track,'ref'|'title'|'artist'|'available'|'duration_ms'|'explicit'>
export interface PlayedPair {
  id: string
  entries: [number, number]
  tracks: [Song, Song]
  origins: SavedOrigin[]
  choice: PreviewChoice
}

function song({ref,title,artist,available,duration_ms,explicit}: Track): Song {
  return {ref,title,artist,available,duration_ms,explicit}
}

export function pairTracks(pair: PlayedPair) {
  const rows = pair.tracks.map(row => ({...row, artists:[], album:null, cover_url:null, url:null}))
  return restoreOrigins(rows, null, pair.origins, new Set(), new Set())
}

function within(value: number, min: number, max: number) {
  return Number.isFinite(value) && value >= min && value <= max
}

/** Не передаём в OfflineAudioContext непроверенные времена, размер огибающей и усиление. */
export function validPair(row: PlayedPair) {
  if (!row || typeof row.id !== 'string' || !row.id || row.id.length > 80 ||
      !Array.isArray(row.entries) || row.entries.length !== 2 || !row.entries.every(Number.isSafeInteger) ||
      !Array.isArray(row.tracks) || row.tracks.length !== 2 || !row.tracks.every(t => t &&
        /^[a-z][a-z0-9]*:[A-Za-z0-9:_-]{1,256}$/.test(t.ref) && typeof t.title === 'string' &&
        typeof t.artist === 'string' && typeof t.available === 'boolean' && within(t.duration_ms,1,86400000)) ||
      !validOrigins(row.origins,row.tracks)) return false
  const choice = row.choice
  const p = choice?.plan
  if (!p || !BLEND_KINDS.includes(p.kind) || typeof p.sync !== 'boolean' ||
      ![choice.bpmA,choice.bpmB,p.tempoA,p.tempoB].every(v => within(v, 20, 500)) ||
      ![.5,1,2].includes(p.beatRatio) || !within(p.bars,1,32) || !within(p.inAtBar,0,p.bars) ||
      !within(p.outMs,0,p.endAMs) || !within(p.endAMs,0,row.tracks[0].duration_ms+1000) ||
      !within(p.inMs,0,row.tracks[1].duration_ms) || !within(p.gainDb,-24,24)) return false
  for (const key of ['ambientTrim','highTrimA','highTrimB'] as const) {
    const values = Reflect.get(p,key)
    if (values !== undefined && (!Array.isArray(values) || values.length > 129 ||
        !values.every(v => within(v, key === 'ambientTrim' ? 0 : -12, key === 'ambientTrim' ? 1 : 0)))) return false
  }
  for (const key of ['bassSwapBar','phraseEndBar'] as const) {
    const bar = Reflect.get(p,key)
    if (bar !== undefined && !within(bar,0,p.bars)) return false
  }
  return true
}

export class SetMap {
  played = $state.raw<PlayedPair[]>([])
  saved = $state.raw<PlayedPair[]>([])
  open = $state(false)
  private sequence = 0
  private owner = ''
  private session = ''

  enter(owner: string | null, session: string) {
    if (this.owner === (owner ?? '') && this.session === session) return
    this.open = false
    this.played = []
    this.saved = []
    this.owner = owner ?? ''
    this.session = session
    if (!owner) return
    try {
      const data = localStorage.getItem(this.key)
      if (!data || data.length > 2_000_000) return
      const rows: PlayedPair[] = JSON.parse(data)
      if (Array.isArray(rows) && rows.length <= MAX_SAVED && rows.every(validPair)) this.saved = rows
    } catch { /* Закрытое хранилище не мешает прослушать текущий сет. */ }
  }

  private get key() { return 'sonar.set-pairs.v1.' + this.owner }

  reset() {
    this.open = false
    this.played = []
  }

  accept(from: Track, to: Track, entries: [number,number], done: {from: Track; to: Track; choice: PreviewChoice} | null) {
    if (!this.owner || !done || done.from.ref !== from.ref || done.to.ref !== to.ref ||
        !entries.every(Number.isSafeInteger) || entries[0] === entries[1]) return
    const row: PlayedPair = {
      id:Date.now().toString(36) + '-' + (++this.sequence).toString(36), entries, tracks:[song(from), song(to)],
      origins:saveOrigins([from,to]), choice:done.choice,
    }
    this.played = [...this.played, row]
  }

  finish() {
    if (this.owner && this.played.length) this.open = true
  }

  toggle(row: PlayedPair) {
    if (!this.owner || (!this.played.includes(row) && !this.saved.includes(row))) return false
    const next = this.saved.some(r => r.id === row.id) ? this.saved.filter(r => r.id !== row.id) : [row,...this.saved]
    if (next.length > MAX_SAVED || !validPair(row)) return false
    try {
      const data = JSON.stringify(next)
      if (data.length > 2_000_000) return false
      localStorage.setItem(this.key,data)
      this.saved = next
      return true
    } catch { return false }
  }
}
