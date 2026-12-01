// Короткая память последних треков (docs/COMMUNITY.md Э8): что плеер шлёт в Rust (`recent_keep`) — не всю очередь,
// а окно вокруг текущего. Правило кольца (`recent_cache/plan.rs`) смотрит только, есть ли сыгранный в очереди, и на
// 2 следующих — окно даёт ему ровно это, поэтому результат тот же, что по всей очереди.

/** Следующих по очереди в окне — как `AHEAD` в `plan.rs`. */
export const RECENT_AHEAD = 2

/** Окно: сыгранные (уникальные, что ещё есть в очереди), текущий, до `RECENT_AHEAD` следующих; `pos` — текущий в нём. */
export function recentWindow(queue: string[], pos: number, played: string[]): { queue: string[]; pos: number } {
  const current = queue[pos]
  if (current === undefined) return { queue: [], pos: 0 }
  const inQueue = new Set(queue)
  const back = [...new Set(played)].filter((r) => r !== current && inQueue.has(r))
  const ahead = queue.slice(pos + 1, pos + 1 + RECENT_AHEAD)
  return { queue: [...back, current, ...ahead], pos: back.length }
}
