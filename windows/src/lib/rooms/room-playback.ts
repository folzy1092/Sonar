// Что делать плееру под состояние комнаты (docs/ROOMS.md §2): чистая функция без плеера и сети — её гоняет vitest,
// исполняет `room-playback.svelte.ts`. Решение «ничего / подстроить скорость / перемотать» — `syncAction`.
import { syncAction } from './room-sync'
import { anchorPosition, type Room } from './room-core'

/** Что сейчас у нас в плеере. */
export interface LocalPlayer {
  ref: string | null
  positionMs: number
  /** Длительность трека в плеере; 0 — ещё не знаем. */
  durationMs: number
  playing: boolean
}

export interface PlaybackPlan {
  /** Нужного трека в плеере нет — загрузить его (потом план строится заново). */
  load: string | null
  /** Должен ли звук идти прямо сейчас. */
  play: boolean
  /** Куда перемотать; null — не трогать. */
  seekMs: number | null
  /** Скорость: в комнате 1×, подстройка — 1 ± 3 %. */
  rate: number
  /** Трек ещё не стартовал: через сколько миллисекунд включить; null — не ждём. */
  startInMs: number | null
}

const IDLE: PlaybackPlan = { load: null, play: false, seekMs: null, rate: 1, startInMs: null }

/** Играющий трек комнаты (`queue[pos]`), закрытая или пустая комната — null. */
export const currentRef = (room: Pick<Room, 'queue' | 'pos' | 'closed'>): string | null => (room.closed ? null : (room.queue[room.pos]?.ref ?? null))

export function planPlayback(room: Room, local: LocalPlayer, serverNow: number): PlaybackPlan {
  const ref = currentRef(room)
  if (!ref) return IDLE
  if (local.ref !== ref) return { ...IDLE, load: ref, play: false }
  // трек у лидера доиграл (а следующего ещё нет или лидер не успел нажать): стоим на конце, трек не перезагружаем
  if (room.playing && local.durationMs > 0 && anchorPosition(room, serverNow) >= local.durationMs) return IDLE
  const act = syncAction(room, local.positionMs, serverNow)
  switch (act.kind) {
    case 'wait':
      // якорь в будущем: встаём в начало и включаем ровно к старту
      return { ...IDLE, seekMs: local.positionMs > 250 || local.playing ? 0 : null, startInMs: act.start_in_ms }
    case 'seek':
      return { ...IDLE, play: room.playing, seekMs: act.position_ms }
    case 'nudge':
      return { ...IDLE, play: true, rate: act.rate }
    case 'none':
      return { ...IDLE, play: room.playing }
  }
}
