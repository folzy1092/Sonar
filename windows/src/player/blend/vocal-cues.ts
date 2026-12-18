import type { Lyrics } from '../../lyrics/core/types'
import type { VocalTiming } from './tail'

const tokensOf = (text: string) => text.normalize('NFKC').toLowerCase().match(/[\p{L}\p{N}]+/gu) ?? []

/** Use only the already-loaded synchronized text; a line display duration may include the whole outro. */
export function vocalTimingOf(data: Lyrics | null, offsetSec: number, durationMs: number): VocalTiming | undefined {
  if (!data?.isSynced || !(durationMs > 0) || !Number.isFinite(durationMs) || !Number.isFinite(offsetSec)) return
  const lines = data.lines.flatMap((line) => {
    const tokens = tokensOf(line.text)
    return Number.isFinite(line.time) && tokens.length ? [{ line, tokens }] : []
  }).sort((a, b) => a.line.time - b.line.time)
  const spans: VocalTiming['spans'][number][] = []
  let timed = 0
  for (let i = 0; i < lines.length; i++) {
    const { line, tokens } = lines[i]
    const before = lines[i - 1]?.line.time ?? -Infinity
    const after = lines[i + 1]?.line.time ?? Infinity
    const rawStart = (line.time - offsetSec) * 1000
    if (rawStart < -2000 || rawStart >= durationMs) continue
    const startMs = Math.max(0, rawStart)
    const wordEnd = (line.words ?? []).reduce((end, word) => {
      if (word.isBackground || !Number.isFinite(word.time) || !(word.duration > 0) ||
          word.time < line.time - 0.4 || word.time > Math.min(after + 0.25, line.time + 12)) return end
      return Math.max(end, word.time + Math.min(word.duration, 1.8))
    }, -Infinity)
    const lineEstimate = Math.max(0.75, Math.min(4.5, tokens.length * 0.37))
    const reported = line.duration > 0 ? Math.min(line.duration, lineEstimate) : lineEstimate
    const sourceEnd = Number.isFinite(wordEnd) ? Math.max(line.time + 0.2, wordEnd) : line.time + reported
    const endMs = Math.min(durationMs, (Math.min(sourceEnd, after) - offsetSec) * 1000)
    if (!(endMs > startMs)) continue
    // Do not discard a short recurring refrain or a short reply interleaved with other lines.
    const short = tokens.length <= 2 && tokens.join('').length <= 9 && endMs - startMs <= 1300
    const nearby = line.time - before <= 2.5 || after - line.time <= 2.5
    const role = line.isBackground || (short && !nearby) ? 'adlib' : 'main'
    if (role === 'main' && Number.isFinite(wordEnd)) timed++
    spans.push({ startMs, endMs, role })
  }
  const main = spans.filter((s) => s.role === 'main')
  if (main.length < 6 || (main.at(-1)!.endMs - main[0].startMs) / durationMs < 0.25 ||
      main.at(-1)!.endMs < durationMs * 0.6) return
  return { confidence: timed / main.length >= 0.6 ? 0.88 : 0.78, spans }
}
