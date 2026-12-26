// Быстрое окно (Ctrl+K) — чистая часть поиска (тесты в quick-core.test.ts): нормализация, раскладка
// (ghbdtn → привет) и нечёткое совпадение по началам слов («sm» → «Sonar Mix», «тайм сна» →
// «Таймер сна»). Без Svelte и API — только строки.

const EN = "`qwertyuiop[]asdfghjkl;'zxcvbnm,."
const RU = 'ёйцукенгшщзхъфывапролджэячсмитьбю'
const UK = "'йцукенгшщзхїфівапролджєячсмитьбю"

const toMap = (from: string, to: string) => new Map([...from].map((c, i) => [c, to[i]] as const))
const EN_RU = toMap(EN, RU)
const EN_UK = toMap(EN, UK)
// обратно: русские и украинские буквы → латиница той же клавиши (общие буквы совпадают);
// ґ — на клавише г (AltGr в обычной украинской раскладке Windows)
const CYR_EN = new Map([...toMap(UK, EN), ...toMap(RU, EN), ['ґ', 'u'] as const])

function convert(text: string, map: Map<string, string>): string {
  return [...text.toLowerCase()].map((c) => map.get(c) ?? c).join('')
}

/** Набрано в английской раскладке, а думал по-русски: `ghbdtn` → `привет`. */
export const enToRu = (text: string) => convert(text, EN_RU)
/** То же для украинской раскладки: `ghbdsn` → `привіт`. */
export const enToUk = (text: string) => convert(text, EN_UK)
/** Обратно: `руддщ` → `hello`. */
export const cyrToEn = (text: string) => convert(text, CYR_EN)

/** Нижний регистр, ё → е, пробелы схлопнуты. */
export function normalize(text: string): string {
  return text.toLowerCase().replace(/ё/g, 'е').replace(/\s+/g, ' ').trim()
}

/** Слова строки (буквы и цифры любого алфавита). */
export function words(text: string): string[] {
  return normalize(text).match(/[\p{L}\p{N}]+/gu) ?? []
}

/** Тот же запрос в других раскладках — без повторов и без самого запроса. */
export function altLayouts(query: string): string[] {
  const q = normalize(query)
  const out = [enToRu(q), enToUk(q), cyrToEn(q)].map(normalize)
  return [...new Set(out)].filter((v) => v && v !== q)
}

/** Ниже этого запрос ищется только по началам слов — по подстроке слишком шумно. */
const MIN_SUBSTRING = 3
/** Раскладка угадана, а не набрана — чуть ниже прямого совпадения. */
const LAYOUT_PENALTY = 1

type Split = { count: number; first: number; skipped: number }

/** Минимум кусков, на которые делится `token`, чтобы каждый был началом очередного слова
 *  (слова можно пропускать). `null` — не делится. Ещё — первое слово и сколько слов пропущено.
 *  Идём от последнего слова к первому. Для каждой позиции в запросе храним лучший
 *  разбор хвоста на уже пройденных словах. Пропуск слова сохраняет этот разбор. */
function chunks(token: string, ws: string[]): Split | null {
  const whole = ws.findIndex(word => word.startsWith(token))
  if (whole !== -1) return { count: 1, first: whole, skipped: 0 }
  if (ws.length < 2 || token.length > ws.reduce((sum, word) => sum + word.length, 0)) return null

  const best = new Array<Split | null>(token.length).fill(null)
  for (let w = ws.length - 1; w >= 0; w--) {
    const word = ws[w]
    // По возрастанию pos хвост справа ещё не использовал текущее слово.
    for (let pos = 0; pos < token.length; pos++) {
      let pick = best[pos]
      for (let len = 1; len <= word.length && pos + len <= token.length; len++) {
        if (word[len - 1] !== token[pos + len - 1]) break
        if (pos + len === token.length) {
          pick = { count: 1, first: w, skipped: 0 }
          break
        }
        const tail = best[pos + len]
        if (!tail) continue
        const count = tail.count + 1
        const skipped = tail.skipped + tail.first - w - 1
        if (!pick || count < pick.count || (count === pick.count && skipped <= pick.skipped)) {
          pick = { count, first: w, skipped }
        }
      }
      best[pos] = pick
    }
  }
  return best[0]
}

/** Насколько `text` подходит под `query` (больше — лучше), `null` — не подходит. Каждое слово
 *  запроса должно найтись: целиком или по кускам — началами слов текста, а от 3 букв — хотя бы
 *  подстрокой (слабо). Выше: совпадение с первого слова, меньше кусков, текст начинается с запроса. */
export function fuzzyScore(query: string, text: string): number | null {
  const q = normalize(query)
  if (!q) return 0
  const t = normalize(text)
  const ws = words(t)
  const qs = words(q)
  if (!qs.length) return t.includes(q) ? 1 : null
  let score = 0
  for (const token of qs) {
    const m = chunks(token, ws)
    if (m) {
      score += 10 - 2 * (m.count - 1) - (m.first === 0 ? 0 : 1) - 0.5 * m.skipped
      if (ws.includes(token)) score += 2
    } else if (token.length >= MIN_SUBSTRING && t.includes(token)) {
      score += 2
    } else {
      return null
    }
  }
  if (t === q) score += 10
  else if (t.startsWith(q)) score += 5
  // при прочих равных — короче текст, точнее попадание
  return score - 0.1 * ws.length
}

/** Лучший счёт по нескольким строкам элемента (название, ключевые слова) и по раскладкам. */
export function bestScore(query: string, texts: readonly string[]): number | null {
  const variants = [{ q: query, penalty: 0 }, ...altLayouts(query).map((q) => ({ q, penalty: LAYOUT_PENALTY }))]
  let best: number | null = null
  for (const { q, penalty } of variants) {
    for (const text of texts) {
      const s = fuzzyScore(q, text)
      if (s !== null && (best === null || s - penalty > best)) best = s - penalty
    }
  }
  return best
}

/** Подходящие элементы — лучшие первыми (при равенстве — исходный порядок). Пустой запрос — все как есть. */
export function rank<T>(items: readonly T[], query: string, textsOf: (item: T) => readonly string[], limit = Infinity): T[] {
  if (!normalize(query)) return items.slice(0, limit)
  return items
    .map((item, i) => ({ item, i, s: bestScore(query, textsOf(item)) }))
    .filter((r): r is { item: T; i: number; s: number } => r.s !== null)
    .sort((a, b) => b.s - a.s || a.i - b.i)
    .slice(0, limit)
    .map((r) => r.item)
}

/** Следующая / предыдущая строка по кругу. */
export function step(index: number, delta: number, length: number): number {
  if (length <= 0) return -1
  return (((index + delta) % length) + length) % length
}

/** Tab — к первой строке следующей группы (Shift+Tab — предыдущей), по кругу. `starts` — индексы
 *  первых строк групп по порядку. */
export function jumpGroup(index: number, starts: readonly number[], back: boolean): number {
  if (!starts.length) return -1
  let g = 0
  for (let i = 0; i < starts.length; i++) if (starts[i] <= index) g = i
  // назад из середины группы — к её началу, как в обычных списках
  if (back && index > starts[g]) return starts[g]
  return starts[step(g, back ? -1 : 1, starts.length)]
}

/** Чередует списки: первый из каждого, потом второй… — сервисы вперемешку, а не один за другим. */
export function interleave<T>(lists: readonly (readonly T[])[]): T[] {
  const out: T[] = []
  const longest = Math.max(0, ...lists.map((l) => l.length))
  for (let i = 0; i < longest; i++) for (const l of lists) if (i < l.length) out.push(l[i])
  return out
}

/** Без повторов по `ref` — первый остаётся на своём месте. */
export function uniqueByRef<T extends { ref: string }>(list: readonly T[]): T[] {
  const seen = new Set<string>()
  return list.filter((x) => !seen.has(x.ref) && !!seen.add(x.ref))
}

/** Поиск в сервисах с запасом на раскладку: сначала запрос как есть, потом каждая другая раскладка
 *  (ghbdsn → «привыт», «привіт») — до первого ответа, где `more` уже не просит искать дальше.
 *  `alive` — запрос ещё актуален (не набрали новый); нет — дальше не идём. */
export async function searchLayouts<R>(
  query: string,
  fetch: (q: string) => Promise<R>,
  more: (r: R) => boolean,
  alive: () => boolean = () => true,
): Promise<R> {
  let found = await fetch(query)
  for (const alt of altLayouts(query)) {
    if (!alive() || !more(found)) break
    found = await fetch(alt)
  }
  return found
}
