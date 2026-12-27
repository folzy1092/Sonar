// R6. План привязан к двум вхождениям. До подтверждения сервера звук не меняется.
import { anchorPosition, type Room } from './room-core'

export interface RoomBlend {
  id: string
  version: number
  stage: 'preparing' | 'unavailable' | 'armed'
  ready: string[]
  a: string
  b: string
  a_out_ms: number
  a_end_ms: number
  b_in_ms: number
  b_end_ms: number
  duration_ms: number
  start_ms: number | null
  gains: [number, number][]
  rates: number[]
}

export function matchesBlend(room: Room, aMs: number, bMs: number) {
  const p = room.blend
  if (!p || p.version !== 1 || !/^b[1-9][0-9]{0,18}$/.test(p.id) || room.closed || room.speed !== 1 ||
      !Array.isArray(p.rates) || p.rates.length !== 2 || p.rates.some(v => v !== 1) ||
      typeof p.a !== 'string' || typeof p.b !== 'string' || p.a === p.b ||
      room.queue[room.pos]?.entry_id !== p.a || room.queue[room.pos + 1]?.entry_id !== p.b ||
      [p.a_out_ms, p.a_end_ms, p.b_in_ms, p.b_end_ms, p.duration_ms, aMs, bMs].some(
        v => !Number.isSafeInteger(v) || v < 0 || v > 86_400_000) ||
      p.duration_ms < 500 || p.duration_ms > 30000 || p.a_out_ms + p.duration_ms !== p.a_end_ms ||
      p.b_in_ms + p.duration_ms >= p.b_end_ms || Math.abs(aMs - p.a_end_ms) > 100 ||
      Math.abs(bMs - p.b_end_ms) > 100 || !Array.isArray(p.gains) || p.gains.length !== 33) return false
  return p.gains.every((row, i) => {
    const angle = i * Math.PI / 64
    return Array.isArray(row) && row.length === 2 && row.every(Number.isFinite) &&
      Math.abs(row[0] - Math.cos(angle)) < 1e-6 && Math.abs(row[1] - Math.sin(angle)) < 1e-6
  }) && p.gains[0][0] === 1 && p.gains[0][1] === 0 && p.gains[32][0] === 0 && p.gains[32][1] === 1
}

export function blendFrame(room: Room, now: number, aMs: number, bMs: number, held: boolean) {
  const p = room.blend
  if (!p || p.stage !== 'armed' || !matchesBlend(room, aMs, bMs) || !Number.isFinite(now) || now < 0 ||
      p.start_ms !== (room.playing ? room.anchor.server_ts_ms + p.a_out_ms - room.anchor.position_ms : null)) return null
  const elapsed = anchorPosition(room, now) - p.a_out_ms
  const fraction = 32 * Math.min(1, Math.max(0, elapsed / p.duration_ms))
  const i = Math.min(31, Math.floor(fraction))
  const gain = (side: 0 | 1) => p.gains[i][side] + (p.gains[i+1][side] - p.gains[i][side]) * (fraction - i)
  return {
    aMs: Math.min(p.a_end_ms, p.a_out_ms + elapsed), bMs: Math.min(p.b_end_ms, p.b_in_ms + Math.max(0, elapsed)),
    aGain: gain(0), bGain: gain(1), runB: !held && room.playing && elapsed >= 0 && p.b_in_ms + elapsed < p.b_end_ms,
    finished: elapsed >= p.duration_ms,
  }
}
