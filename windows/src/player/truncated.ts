import type { StreamUrl } from '../lib/api'

// Обрезанный поток: сервис отдал только отрывок трека и не сказал об этом (без флага preview).
// Узнаём по длине: метаданные трека говорят «4 минуты», а играет полминуты.

/** Короче этого трек не проверяем: у коротких треков метаданные и поток расходятся на обычную погрешность. */
export const CUT_MIN_EXPECTED_MS = 60_000
/** Доля ожидаемой длины, ниже которой поток считается обрезанным. */
export const CUT_RATIO = 0.6

const usable = (ms: number) => Number.isFinite(ms) && ms > 0

// У VBR-файла WebKit оценивает длину по первым пакетам. Для Ogg/Opus она может
// отличаться на секунды от последней гранулы, которую считывает индексатор.
// До loadedmetadata не разрешаем переход, даже если индекс уже знает длину.
export function playbackDuration(elementMs: number, indexedMs?: number) {
  if (!usable(elementMs)) return 0
  return indexedMs !== undefined && usable(indexedMs) && Math.abs(elementMs - indexedMs) > 250
    ? indexedMs : elementMs
}

/** Трек доиграл до конца потока, но сыграно меньше `CUT_RATIO` ожидаемого: это был отрывок.
 *  `expectedMs` — длина из метаданных трека, `playedMs` — позиция конца потока. */
export function isCutShort(expectedMs: number, playedMs: number): boolean {
  if (!usable(expectedMs) || !usable(playedMs)) return false
  return expectedMs >= CUT_MIN_EXPECTED_MS && playedMs < expectedMs * CUT_RATIO
}

/** Элемент сам сообщает длительность потока короче `CUT_RATIO` ожидаемой — поток обрезан ещё до конца. */
export function isShortStream(expectedMs: number, elementDurationMs: number): boolean {
  return isCutShort(expectedMs, elementDurationMs)
}

/** Метаданные карточки не доказывают длину файла, пока сам дек её не сообщил. */
export function streamExtent(expectedMs: number, durationMs: number, preview: boolean): 'preview' | 'unknown' | 'full' {
  if (preview || isShortStream(expectedMs, durationMs)) return 'preview'
  return usable(durationMs) ? 'full' : 'unknown'
}


/** An analysis map is timed to the decoded audio, not the catalogue item.
 * Small codec/container differences are normal; a different extent must not
 * schedule an early DJ exit on the currently playing recording. */
export function analysisMatchesPlaybackDuration(analysisMs: number, durationMs: number): boolean {
  return usable(analysisMs) && usable(durationMs) &&
    Math.abs(analysisMs - durationMs) <= Math.max(3000, Math.max(analysisMs, durationMs) * 0.05)
}

/** Provider provenance, not the catalogue card or the reason for an earlier fallback. */
export function rejectYandexPreview(ref: string, stream: Pick<StreamUrl, 'signal' | 'via' | 'source' | 'preview'>,
    expectedMs: number, measuredMs: number): boolean {
  const actual = stream.signal?.service ?? stream.via?.service ?? ref.split(':')[0]
  const yandex = actual === 'ym' || ref.startsWith('ym:') || stream.source === 'ym'
  if (stream.preview && yandex) return true
  // Do not infer the length from the queue position, the catalogue, or a partial buffer.
  return actual === 'ym' && isShortStream(expectedMs, measuredMs)
}
