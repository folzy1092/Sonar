// «Продолжить с …» очередью (ROADMAP «Передать очередь на другое устройство»): другое устройство шлёт серверу окно
// очереди — до 200 ref вокруг текущего (`now_push.rs` / iPhone `NowPush.swift`) и её полную длину `queue_total`.
// Здесь — чистые правила: какие ref берём, как собрать треки из карточек и сколько осталось за окном.
// Правила менять в обоих местах: здесь и на iPhone `ios/Sonar/Core/Account/QueueHandoff.swift`.
import { canBackfill } from './track-backfill'

/** Больше окна сервер и не пришлёт (`QUEUE_MAX` в `now_push.rs`). */
export const HANDOFF_MAX = 200

export interface HandoffState {
  ref: string
  queue?: unknown
  queue_index?: unknown
  queue_total?: unknown
}

export interface HandoffPlan {
  refs: string[]
  /** Где в `refs` текущий трек. */
  index: number
  /** Сколько треков очереди за окном — «и ещё N треков». */
  more: number
}

const isCount = (v: unknown): v is number => typeof v === 'number' && Number.isInteger(v) && v >= 0

/** Окно очереди из чужого состояния. Окно битое (не список, индекс мимо, на индексе не текущий трек) — один
 *  текущий трек: лучше честно продолжить его, чем начать чужую очередь не с того места. */
export function handoffPlan(state: HandoffState): HandoffPlan {
  const queue = Array.isArray(state.queue) ? state.queue.slice(0, HANDOFF_MAX) : null
  const index = state.queue_index
  const valid =
    !!queue &&
    isCount(index) &&
    index < queue.length &&
    queue[index] === state.ref &&
    queue.every((r) => typeof r === 'string' && r.length > 0)
  if (!valid) return { refs: [state.ref], index: 0, more: 0 }
  const refs = queue as string[]
  const total = isCount(state.queue_total) ? state.queue_total : refs.length
  return { refs, index, more: Math.max(0, total - refs.length) }
}

export interface HandoffCard {
  ref: string
  title?: string | null
}

/** Чьи карточки дотягивать у сервиса: без названия и такие, что сервис умеет (`sc:` / `ym:`), без повторов.
 *  Порядок — от текущего трека вперёд, потом то, что было до него: не всё дотянется — пусть выпадет прошлое. */
export function missingRefs(plan: HandoffPlan, cards: ReadonlyMap<string, HandoffCard>): string[] {
  const ordered = [...plan.refs.slice(plan.index), ...plan.refs.slice(0, plan.index)]
  return [...new Set(ordered)].filter((r) => !cards.get(r)?.title && canBackfill(r))
}

/** Очередь треков по порядку окна: ref без карточки с названием выпадает (играть нечего — ни названия, ни
 *  ссылки), текущий трек остаётся всегда (`current` — его карточка из состояния). Индекс пересчитан. */
export function assemble<T extends HandoffCard>(
  plan: HandoffPlan,
  cards: ReadonlyMap<string, T>,
  current: T,
): { tracks: T[]; index: number } {
  const tracks: T[] = []
  let index = 0
  plan.refs.forEach((ref, i) => {
    const card = cards.get(ref)
    if (i === plan.index) {
      index = tracks.length
      tracks.push(card?.title ? card : current)
    } else if (card?.title) {
      tracks.push(card)
    }
  })
  return { tracks, index }
}
