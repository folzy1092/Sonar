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
