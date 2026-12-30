import type { Track } from '../api'
import { ROOM_QUEUE_MAX, type Room } from './room-core'
import { shareableTrack } from './room-seed'

export type BatchInput = { refs: readonly string[]; skipped: number; tooLong: boolean }
export type BatchMode = 'append' | 'propose'
export type BatchAttempt = { room: string; rev: number; mode: BatchMode; request: string; refs: readonly string[] }
export type BatchProposal = { id: string; by: string; count: number; refs: string[] }
export type BatchReply = { status: 'appended' | 'proposed' | 'accepted' | 'rejected' | 'expired'; count: number; room: Room }

export function batchInput(rows: Iterable<Track | undefined>): BatchInput {
  const refs: string[] = []
  let skipped = 0, tooLong = false
  for (const row of rows) {
    const track = shareableTrack(row)
    if (!track) skipped++
    else if (refs.length < ROOM_QUEUE_MAX) refs.push(track.ref)
    else tooLong = true
  }
  return { refs, skipped, tooLong }
}

type Post = (path: string, body: Record<string, unknown>) => Promise<unknown>

/** Retries use the exact same request and revision. Never send parts after room/account change. */
export async function sendBatch(attempt: BatchAttempt, post: Post, active: () => boolean): Promise<BatchReply | null> {
  const total = attempt.refs.length
  if (!total || total > ROOM_QUEUE_MAX) throw new Error('room:bad_queue')
  const base = `rooms/${encodeURIComponent(attempt.room)}/queue`
  const envelope = { request_id: attempt.request, total }
  for (let i = 0; i < total; i += 100) {
    if (!active()) return null
    const part = i / 100
    const ack = await post(base + '/part', { ...envelope, part, refs: attempt.refs.slice(i, i + 100) }) as {part?:number;total?:number} | null
    if (ack?.part !== part || ack.total !== total) throw new Error('room:queue_incomplete')
  }
  if (!active()) return null
  const result = await post(base + '/finish', { ...envelope, mode: attempt.mode, rev: attempt.rev }) as BatchReply
  if (!active()) return null
  if (!result || result.count !== total || result.room?.id !== attempt.room ||
      !(attempt.mode === 'append' ? result.status === 'appended' : ['proposed','accepted','rejected','expired'].includes(result.status))) {
    throw new Error('room:queue_incomplete')
  }
  return result
}
