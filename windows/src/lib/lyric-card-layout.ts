// Раскладка карточки строк «как Genius» (docs/PACK_2.md §5): выбранные строки текста — каждая своей белой
// плашкой; кегль подбирается по длине, длинное переносится по словам, слово шире строки (и сплошной CJK-текст)
// режется по знакам; не влезло даже мелким кеглем — хвост обрезается с «…».
// Ширину текста меряет вызывающий (`measure`): на ПК — canvas, на iPhone — UIFont. Тот же алгоритм —
// iPhone `Core/Share/LyricCardLayout.swift`, общий пример — `site/src/lib/lyric-card.fixture.json`
// (менять в обоих местах вместе с примером).

export type LyricCardFormat = 'feed' | 'story'

export interface LyricCardSpec {
  width: number
  height: number
  maxSize: number
  minSize: number
  maxRows: number
}

/** Лента 4:5 и сторис 9:16; кегль и сколько строк плашек всего влезает. */
export const LYRIC_CARD: Record<LyricCardFormat, LyricCardSpec> = {
  feed: { width: 1080, height: 1350, maxSize: 64, minSize: 36, maxRows: 9 },
  story: { width: 1080, height: 1920, maxSize: 72, minSize: 40, maxRows: 12 },
}

/** Ширина текста внутри плашки, px карточки. */
export const LYRIC_TEXT_WIDTH = 832
/** Больше строк в карточку не берём. */
export const LYRIC_MAX_LINES = 4
export const LYRIC_SIZE_STEP = 4

const ELLIPSIS = '…'

/** Ширина `text` кеглем `size`. */
export type LyricMeasure = (text: string, size: number) => number

export interface LyricCardLayout {
  size: number
  /** По плашке на выбранную строку, внутри — строки после переноса. */
  plates: string[][]
  /** Что-то не влезло: строк больше четырёх или текст обрезан «…». */
  truncated: boolean
}

/** Перенос `text` в ширину `width`. */
export function wrapLyric(text: string, size: number, width: number, measure: LyricMeasure): string[] {
  const fits = (s: string) => measure(s, size) <= width
  const rows: string[] = []
  let line = ''
  for (const word of text.trim().split(/\s+/).filter(Boolean)) {
    const next = line ? `${line} ${word}` : word
    if (fits(next)) {
      line = next
      continue
    }
    if (fits(word)) {
      rows.push(line)
      line = word
      continue
    }
    // слово шире строки (или сплошной CJK) — продолжаем текущую строку по знакам
    let cur = line ? `${line} ` : ''
    for (const ch of Array.from(word)) {
      if (cur.trim() && !fits(cur + ch)) {
        rows.push(cur.trimEnd())
        cur = ch
      } else cur += ch
    }
    line = cur
  }
  if (line) rows.push(line)
  return rows
}

/** Срезать с конца, пока строка с «…» не влезет. */
function ellipsize(text: string, size: number, width: number, measure: LyricMeasure): string {
  let chars = Array.from(text)
  while (chars.length && measure(`${chars.join('').trimEnd()}${ELLIPSIS}`, size) > width) chars = chars.slice(0, -1)
  return `${chars.join('').trimEnd()}${ELLIPSIS}`
}

const rowCount = (plates: string[][]) => plates.reduce((n, p) => n + p.length, 0)

/** Оставить первые `budget` строк; последняя оставшаяся — с «…». */
function cut(plates: string[][], budget: number, size: number, measure: LyricMeasure): string[][] {
  const out: string[][] = []
  let left = budget
  for (const plate of plates) {
    if (left <= 0) break
    if (plate.length <= left) {
      out.push(plate)
      left -= plate.length
      continue
    }
    const kept = plate.slice(0, left)
    out.push([...kept.slice(0, -1), ellipsize(kept[kept.length - 1], size, LYRIC_TEXT_WIDTH, measure)])
    left = 0
  }
  return out
}

export function layoutLyricCard(lines: string[], format: LyricCardFormat, measure: LyricMeasure): LyricCardLayout {
  const spec = LYRIC_CARD[format]
  const picked = lines.map((l) => l.trim()).filter(Boolean)
  const kept = picked.slice(0, LYRIC_MAX_LINES)
  const over = picked.length > LYRIC_MAX_LINES
  const wrapAt = (size: number) => kept.map((l) => wrapLyric(l, size, LYRIC_TEXT_WIDTH, measure))
  for (let size = spec.maxSize; size >= spec.minSize; size -= LYRIC_SIZE_STEP) {
    const plates = wrapAt(size)
    if (rowCount(plates) <= spec.maxRows) return { size, plates, truncated: over }
  }
  return { size: spec.minSize, plates: cut(wrapAt(spec.minSize), spec.maxRows, spec.minSize, measure), truncated: true }
}
