import type { Track, api } from './api'
import { IMPLEMENTED, serviceOf, type ServiceId } from './services'
import { isMoodKey, normalizeMoods, toggleMood, type MoodKey } from './track-moods'
import { selKey } from './track-select'

export type BatchAction =
  | { kind:'tag'; tag:MoodKey; add:boolean }
  | { kind:'source'; target:ServiceId | null }
  | { kind:'repair' }
  | { kind:'save' | 'drop' }

export type BatchState = 'ready' | 'done' | 'queued' | 'failed' | 'same' | 'missing' | 'changed'

export interface BatchRow {
  track: Track
  count: number
  state: BatchState
  before?: string
  after?: string
  moods?: MoodKey[]
  target?: ServiceId | null
}

export type BatchPort = Pick<typeof api,'trackMoods'|'setTrackMoods'|'trackSources'|'setTrackSource'|
  'trackAudioStorage'|'downloadsRemove'|'downloadTracks'>

export const sources = IMPLEMENTED.filter(s => s.caps.search && s.caps.stream && s.id !== 'local')

/** Выбор принадлежит вхождениям, а источник, теги и копия на диске — самой записи. */
export function batchIdentity(tracks: readonly Track[]) {
  return JSON.stringify(tracks.map(t => [selKey(t),t.ref,t.title,t.artist,t.available]))
}

export function batchRows(tracks: readonly Track[]) {
  const rows = new Map<string,BatchRow>()
  for (const track of tracks) {
    const prior = rows.get(track.ref)
    if (prior) prior.count++
    else rows.set(track.ref,{track,count:1,state:'ready'})
  }
  return [...rows.values()]
}

export async function previewRow(port: BatchPort, row: BatchRow, action: BatchAction): Promise<BatchRow> {
  const {track,count} = row
  const {ref} = track
  const base = {track,count}
  if (action.kind === 'tag') {
    const raw = await port.trackMoods(ref)
    if (!raw.every(isMoodKey)) return {...base,state:'changed'}
    const old = normalizeMoods(raw)
    if (old.includes(action.tag) === action.add) return {...base,state:'same'}
    const moods = toggleMood(old, action.tag)
    return {...base,state:'ready',before:old.join(','),after:moods.join(','),moods}
  }
  if (ref.startsWith('local:')) return {...base,state:'missing'}
  if (action.kind === 'source' || action.kind === 'repair') {
    const {services,pinned} = await port.trackSources(ref,track)
    // track_sources может вернуть уже закреплённый сервис, даже если его двойник не найден.
    // Ни он, ни исходный сервис с подтверждённым отказом не считаются новой заменой.
    const target = action.kind === 'repair'
      ? services.find(id=>id!==serviceOf(ref) && id!==pinned && sources.some(s=>s.id===id))
      : action.target
    if (target === undefined) return {...base,state:'missing'}
    if (target === pinned) return {...base,state:'same'}
    if (target && (!services.includes(target) || !sources.some(s=>s.id===target))) return {...base,state:'missing'}
    return {...base,state:'ready',target,before:pinned ?? 'auto',after:target ?? 'auto'}
  }
  if (!serviceOf(ref)) return {...base,state:'missing'}
  const saved = await port.trackAudioStorage(ref) === 'downloaded'
  const save = action.kind === 'save'
  if (save && !track.available) return {...base,state:'missing'}
  return {...base,state: saved === save ? 'same' : 'ready', before:String(saved),after:String(save)}
}

/** Перепроверяем каждую запись до изменения и после любого ожидания проверяем владельца. */
export async function applyRow(port:BatchPort, row:BatchRow, action:BatchAction, current:()=>boolean): Promise<BatchState> {
  if (row.state !== 'ready' || !current()) return row.state
  const next = await previewRow(port,row,action)
  if (!current() || next.state !== 'ready' || next.before !== row.before || next.after !== row.after) return 'changed'
  const ref = row.track.ref
  switch (action.kind) {
    case 'tag': {
      const saved = await port.setTrackMoods(ref, next.moods!)
      return normalizeMoods(saved).join(',') === row.after ? 'done' : 'failed'
    }
    case 'repair':
    case 'source':
      await port.setTrackSource(ref,next.target!)
      return 'done'
    case 'drop':
      await port.downloadsRemove([ref])
      return current() && await port.trackAudioStorage(ref) !== 'downloaded' ? 'done' : 'failed'
    case 'save': {
      const accepted = await port.downloadTracks([row.track])
      if (current() && await port.trackAudioStorage(ref) === 'downloaded') return 'done'
      return accepted === 1 ? 'queued' : 'failed'
    }
  }
}

export function retryable(state: BatchState) {
  return state === 'failed' || state === 'changed' || state === 'missing'
}
