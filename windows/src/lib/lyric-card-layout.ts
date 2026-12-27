// Раскладка карточки строк (docs/PACK_2.md §5): выбранные строки текста идут крупным набором, каждая — своим
// абзацем; кегль подбирается по длине, длинное переносится по словам, слово шире строки (и сплошной CJK-текст)
// режется по знакам; не влезло даже мелким кеглем — хвост обрезается с «…». Перенос выровнен: строки примерно
// одной длины, без висящего короткого слова в конце, а предлоги и союзы в 1–2 буквы не остаются в конце строки.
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
  feed: { width: 1080, height: 1350, maxSize: 76, minSize: 44, maxRows: 7 },
  story: { width: 1080, height: 1920, maxSize: 88, minSize: 48, maxRows: 10 },
}

/** Ширина набора, px карточки. */
export const LYRIC_TEXT_WIDTH = 880
/** Больше строк в карточку не берём. */
export const LYRIC_MAX_LINES = 4
export const LYRIC_SIZE_STEP = 4

const ELLIPSIS = '…'

/** Ширина `text` кеглем `size`. */
export type LyricMeasure = (text: string, size: number) => number

export interface LyricCardLayout {
  size: number
  /** По абзацу на выбранную строку, внутри — строки после переноса. */
  verses: string[][]
  /** Что-то не влезло: строк больше четырёх или текст обрезан «…». */
  truncated: boolean
}

const SHORT_WORD = /^\p{L}{1,2}$/u

/** Слова без пробелов; слово в 1–2 буквы («в», «на», «я») склеено со следующим, чтобы не висело в конце строки.
 *  `glue = false` — без склейки (запасной ход, когда склеенная цепочка не влезла в строку). */
function tokens(text: string, glue: boolean): string[] {
  const out: string[] = []
  let held = ''
  for (const word of text.trim().split(/\s+/).filter(Boolean)) {
    const token = held ? `${held} ${word}` : word
    if (glue && SHORT_WORD.test(word)) held = token
    else {
      out.push(token)
      held = ''
    }
  }
  if (held) out.push(held)
  return out
}

// Как Character в Swift. Не отрываем диакритику и части составного знака при переносе и сокращении.
const segmenter = new Intl.Segmenter(undefined, { granularity: 'grapheme' })
export const cardCharacters = (text: string) => Array.from(segmenter.segment(text), part => part.segment)

/** Жадный перенос слов в ширину `width`. */
function greedy(words: string[], size: number, width: number, measure: LyricMeasure): string[] {
  const fits = (s: string) => measure(s, size) <= width
  const rows: string[] = []
  let line = ''
  for (const word of words) {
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
    for (const ch of cardCharacters(word)) {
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

/** Перенос `text` в ширину `width`: столько же строк, сколько даёт жадный, но самая узкая ширина, при которой
 *  их столько же, — так последняя строка не остаётся одним словом. */
export function wrapLyric(text: string, size: number, width: number, measure: LyricMeasure): string[] {
  let words = tokens(text, true)
  // цепочка коротких слов шире строки — не склеиваем, иначе слово порвётся посреди
  if (words.some((w) => measure(w, size) > width)) words = tokens(text, false)
  const rows = greedy(words, size, width, measure)
  if (rows.length < 2) return rows
  const widest = Math.ceil(Math.max(...words.map((w) => measure(w, size))))
  if (widest > width) return rows
  let lo = widest
  let hi = Math.floor(width)
  while (lo < hi) {
    const mid = Math.floor((lo + hi) / 2)
    if (greedy(words, size, mid, measure).length <= rows.length) hi = mid
    else lo = mid + 1
  }
  return greedy(words, size, lo, measure)
}

/** Срезать с конца, пока строка с «…» не влезет. */
function ellipsize(text: string, size: number, width: number, measure: LyricMeasure): string {
  let chars = cardCharacters(text)
  while (chars.length && measure(`${chars.join('').trimEnd()}${ELLIPSIS}`, size) > width) chars = chars.slice(0, -1)
  return `${chars.join('').trimEnd()}${ELLIPSIS}`
}

const rowCount = (verses: string[][]) => verses.reduce((n, p) => n + p.length, 0)

/** Оставить первые `budget` строк; последняя оставшаяся — с «…». */
function cut(verses: string[][], budget: number, size: number, measure: LyricMeasure): string[][] {
  const out: string[][] = []
  let left = budget
  for (const verse of verses) {
    if (left <= 0) break
    if (verse.length <= left) {
      out.push(verse)
      left -= verse.length
      continue
    }
    const kept = verse.slice(0, left)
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
    const verses = wrapAt(size)
    if (rowCount(verses) <= spec.maxRows) return { size, verses, truncated: over }
  }
  return { size: spec.minSize, verses: cut(wrapAt(spec.minSize), spec.maxRows, spec.minSize, measure), truncated: true }
}
