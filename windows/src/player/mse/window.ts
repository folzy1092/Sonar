// Сколько держать в SourceBuffer: впереди — около 6 МБ (10…60 с), позади — 20 с, чистка с запасом,
// чтобы не дёргать remove() на каждом кадре. Тут только расчёты, без браузера.

export type Range = readonly [start: number, end: number]

const AHEAD_BYTES = 6 << 20
const AHEAD_MIN_SEC = 10
const AHEAD_MAX_SEC = 60
export const BEHIND_KEEP_SEC = 20
const BEHIND_SLACK_SEC = 10
/** после QuotaExceededError оставить позади только это */
export const BEHIND_TIGHT_SEC = 2
/** цель чуть дальше докачанного — подождать, а не рвать поток */
const WAIT_SPAN_SEC = 8
/** держим в памяти JS не больше этого, пока SourceBuffer занят */
export const QUEUE_LIMIT_BYTES = 8 << 20

/** На сколько секунд вперёд качать при таком битрейте (байт/с). */
export function aheadSeconds(byteRate: number): number {
  if (!(byteRate > 0)) return AHEAD_MIN_SEC
  return Math.min(AHEAD_MAX_SEC, Math.max(AHEAD_MIN_SEC, AHEAD_BYTES / byteRate))
}

/** Буфер впереди уже полный — чтение можно придержать. */
export const aheadFull = (bufferedEnd: number, current: number, ahead: number) => bufferedEnd - current >= ahead

/** Что убрать позади: `[start, end)` или null. `tight` — после переполнения квоты. */
export function evictRange(ranges: readonly Range[], current: number, tight = false): Range | null {
  if (!ranges.length) return null
  const start = ranges[0][0]
  const keep = tight ? BEHIND_TIGHT_SEC : BEHIND_KEEP_SEC
  const slack = tight ? 0 : BEHIND_SLACK_SEC
  const end = current - keep
  if (end - start <= slack || end <= start) return null
  return [start, end]
}

export type SeekPlan = 'buffered' | 'wait' | 'jump'

/**
 * Перемотка на `target`: уже в буфере, догрузится сама (поток идёт и цель рядом с концом буфера)
 * или нужен прыжок с новой позиции файла.
 */
export function seekPlan(target: number, ranges: readonly Range[], fetching: boolean): SeekPlan {
  for (const [s, e] of ranges) if (target >= s && target < e) return 'buffered'
  if (!fetching) return 'jump'
  const tail = ranges.find(([s, e]) => target >= s && target < e + WAIT_SPAN_SEC)
  return tail ? 'wait' : 'jump'
}

/** TimeRanges → массив. */
export const rangesOf = (t: TimeRanges): Range[] => Array.from({ length: t.length }, (_, i) => [t.start(i), t.end(i)] as const)
