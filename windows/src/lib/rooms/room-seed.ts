import type { Track } from '../api'
import { ROOM_QUEUE_MAX, type Room } from './room-core'
import { isRoomContext } from './room-context'

export type SeedMode = 'all' | 'current' | 'empty'
type QueueSource = {
  tracks: readonly Track[]
  order: readonly number[]
  entryIds: readonly number[]
  pos: number
  positionMs: number
  playing: boolean
  context: string | null
}

export interface RoomSeed {
  tracks: readonly Track[]
  pos: number
  positionMs: number
  playing: boolean
  skipped: number
  currentAvailable: boolean
  tooLong: boolean
  mode: SeedMode
  requestId: string
  stillCurrent?: () => boolean
  expired?: () => void
  /** Личные идентификаторы только для сверки предпросмотра, в сеть не отправляются. */
  occurrences: readonly number[]
}

const catalog = /^(?:(?:sc|ym):[0-9]{1,24}|yt:[a-zA-Z0-9_-]{1,32}|sp:[a-zA-Z0-9]{1,32}|vk:-?[0-9]{1,20}_[0-9]{1,20})$/
export function shareableTrack(track?: Track | null): Track | null {
  return track?.available && catalog.test(track.ref) ? track : null
}

/** Обход именно порядка воспроизведения, включая уже сыгранное. Пропуск не сдвигает выбор на другой дубль. */
export function prepareSeed(source: QueueSource, mode: SeedMode = 'all', requestId = crypto.randomUUID() as string): RoomSeed {
  const tracks: Track[] = [], occurrences: number[] = []
  let pos = -1, skipped = 0
  if (mode !== 'empty' && !isRoomContext(source.context)) {
    for (const [i, slot] of source.order.entries()) {
      if (mode === 'current' && i !== source.pos) continue
      const track = shareableTrack(source.tracks[slot])
      if (!track) {
        skipped++
        continue
      }
      if (i === source.pos) pos = tracks.length
      tracks.push(track)
      occurrences.push(source.entryIds[slot])
    }
  }
  const currentAvailable = pos >= 0
  return {
    requestId, tracks, occurrences, pos: Math.max(0, pos), mode, skipped, currentAvailable,
    playing: currentAvailable && source.playing,
    positionMs: currentAvailable && Number.isFinite(source.positionMs) ? Math.max(0, Math.round(source.positionMs)) : 0,
    tooLong: tracks.length > ROOM_QUEUE_MAX,
  }
}

/** Время меняется при прослушивании, личность строки и порядок — только при изменении очереди. */
export function sameSelection(a: RoomSeed, b: RoomSeed): boolean {
  return a.mode === b.mode && a.pos === b.pos && a.currentAvailable === b.currentAvailable &&
    a.skipped === b.skipped && a.tracks.length === b.tracks.length &&
    a.tracks.every((tr, i) => b.tracks[i].ref === tr.ref && a.occurrences[i] === b.occurrences[i])
}

type Post = (path: string, body: Record<string, unknown>) => Promise<unknown>

/** Каждая часть идемпотентна. Без подтверждения всех частей финальный запрос не посылается. */
export async function sendSeed(seed: RoomSeed, invite: string[], post: Post, active: () => boolean): Promise<Room | null> {
  const total = seed.tracks.length
  if (total > ROOM_QUEUE_MAX || (seed.mode !== 'empty' && !total)) throw new Error('room:bad_queue')
  const envelope = { request_id: seed.requestId, total }
  const rows = seed.tracks.map(track => track.ref)
  const check = () => {
    if (!active()) return false
    if (seed.stillCurrent && !seed.stillCurrent()) throw new Error('room:queue_changed')
    return true
  }
  for (let i = 0; i < total; i += 100) {
    if (!check()) return null
    const part = i / 100
    const refs = rows.slice(i, i + 100)
    const ack = await post('rooms/queue/part', { ...envelope, part, refs }) as { part?: number; total?: number } | null
    if (ack?.part !== part || ack.total !== total) throw new Error('room:queue_incomplete')
  }
  if (!check()) return null
  const room = await post('rooms/queue/create', {
    ...envelope, invite, pos: seed.pos, position_ms: seed.positionMs, playing: seed.playing,
  }) as Room
  return check() ? room : null
}
