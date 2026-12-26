// Что делать плееру под состояние комнаты (docs/ROOMS.md §2): чистая функция без плеера и сети — её гоняет vitest,
// исполняет `room-playback.svelte.ts`. Решение «ничего / подстроить скорость / перемотать» — `syncAction`.
// Менять в обоих местах: android core/rooms/RoomPlayback.kt, ios Core/Rooms/RoomPlayback.swift (правило «Синхронизировать»:
// `force` — слушатель просит встать на якорь сейчас, `canResync` — кому показывать кнопку).
import { syncAction } from './room-sync'
import { anchorPosition, canControl, roomSpeed, type Room } from './room-core'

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
  /** Общая скорость с временной поправкой ±3 %. */
  rate: number
  /** Трек ещё не стартовал: через сколько миллисекунд включить; null — не ждём. */
  startInMs: number | null
}

const IDLE: PlaybackPlan = { load: null, play: false, seekMs: null, rate: 1, startInMs: null }

/** Играющий трек комнаты (`queue[pos]`), закрытая или пустая комната — null. */
export const currentRef = (room: Pick<Room, 'queue' | 'pos' | 'closed'>): string | null => (room.closed ? null : (room.queue[room.pos]?.ref ?? null))

/**
 * «Синхронизировать» видна слушателю: он в комнате, пульт не у него (у ведущего якорь — он сам) и в комнате есть что играть.
 * Менять в обоих местах: android `RoomsLogic.canResync`.
 */
export const canResync = (room: Room, me: string, detached = false): boolean =>
  room.members.some((m) => m.username === me) && (detached || !canControl(room, me)) && currentRef(room) !== null

/**
 * @param force «Синхронизировать»: слушатель просит встать на якорь прямо сейчас — даже если расхождение мелкое (тогда
 *   подстройка скоростью и «всё хорошо» заменяются перемоткой на позицию лидера, общая скорость). Загрузка трека, будущий
 *   якорь и конец трека остаются как есть.
 */
export function planPlayback(room: Room, local: LocalPlayer, serverNow: number, force = false): PlaybackPlan {
  const ref = currentRef(room)
  if (!ref) return IDLE
  const base = { ...IDLE, rate: roomSpeed(room) }
  if (local.ref !== ref) return { ...base, load: ref, play: false }
  // трек у лидера доиграл (а следующего ещё нет или лидер не успел нажать): стоим на конце, трек не перезагружаем
  if (room.playing && local.durationMs > 0 && anchorPosition(room, serverNow) >= local.durationMs) return base
  const act = syncAction(room, local.positionMs, serverNow)
  switch (act.kind) {
    case 'wait':
      // якорь в будущем: встаём в начало и включаем ровно к старту
      return { ...base, seekMs: local.positionMs > 250 || local.playing ? 0 : null, startInMs: act.start_in_ms }
    case 'seek':
      return { ...base, play: room.playing, seekMs: act.position_ms }
    case 'nudge': {
      const adjusted = Math.max(0.5, Math.min(2, base.rate * act.rate))
      return force || adjusted === base.rate
        ? { ...base, play: true, seekMs: anchorPosition(room, serverNow) }
        : { ...base, play: true, rate: adjusted }
    }
    case 'none':
      return { ...base, play: room.playing, seekMs: force ? anchorPosition(room, serverNow) : null }
  }
}
