// Музыка итогов (docs/COMMUNITY.md Э7): с первого слайда играет трек №1 периода. Чистый выбор —
// без плеера и сети; iPhone — `Core/Stats/RecapMusic.swift` (правила менять в обоих местах).
import type { Track, TrackStat } from './api'

/** Контекст очереди итогов: автоплей похожих в нём ничего не дописывает. */
export const RECAP_CONTEXT = 'recap'

/** Сколько секунд трек итогов плавно набирает громкость и гаснет. */
export const RECAP_FADE_SEC = 1.5

/** Выбор трека: топ по порядку, первый из доступных (`allowed`, не из `skip` — уже не сыгравших). Нет — null. */
export function pickRecapTrack(top: readonly TrackStat[], allowed: (t: TrackStat) => boolean, skip: ReadonlySet<string> = new Set()): TrackStat | null {
  return top.find((t) => !!t.ref && !skip.has(t.ref) && allowed(t)) ?? null
}

/** Трек плеера из строки статистики (длину и обложку при загрузке дотянет `track-backfill`). */
export function trackFromStat(s: TrackStat): Track {
  return {
    ref: s.ref,
    title: s.title,
    artist: s.artist,
    artists: [],
    album: null,
    duration_ms: 0,
    cover_url: s.cover_url,
    url: null,
    explicit: false,
    available: true,
  }
}

/** Множитель громкости на шаге `t` (0…1) плавного входа или выхода: кубическое замедление. */
export function fadeK(t: number, dir: 'in' | 'out'): number {
  const k = Math.max(0, Math.min(1, t))
  const eased = 1 - (1 - k) ** 3
  return dir === 'in' ? eased : 1 - eased
}
