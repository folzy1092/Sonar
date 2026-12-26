// Сравнение уже имеющихся имён. Варианты запроса, имена и история остаются на устройстве.
import { altLayouts, normalize, words } from './quick-core'

const spelling: Record<string, string> = {
  а:'a', б:'b', в:'v', г:'g', д:'d', е:'e', ж:'zh', з:'z', и:'i', й:'y', к:'k', л:'l',
  м:'m', н:'n', о:'o', п:'p', р:'r', с:'s', т:'t', у:'u', ф:'f', х:'kh', ц:'ts',
  ч:'ch', ш:'sh', щ:'shch', ъ:'', ы:'y', ь:'', э:'e', ю:'yu', я:'ya', і:'i', ї:'yi', є:'ye', ґ:'g',
}
const cyrillic = /[а-яіїєґ]/
function latin(word: string) {
  if (!cyrillic.test(word)) return word
  return word.replace(/[ьъ]е/g, 'ye').replace(/[а-яіїєґ]/g, ch => spelling[ch])
}

/** Одна замена, вставка, потеря или перестановка соседних букв. Не угадываем номера и короткие слова. */
function typo(a: string, b: string) {
  if (a.length < 4 || b.length < 4 || a.length > 64 || Math.abs(a.length - b.length) > 1 ||
      /\p{N}/u.test(a) || /\p{N}/u.test(b)) return false
  let i = 0
  while (i < a.length && a[i] === b[i]) i++
  if (a.length < b.length) return a.slice(i) === b.slice(i+1)
  if (a.length > b.length) return a.slice(i+1) === b.slice(i)
  return a.slice(i+1) === b.slice(i+1) ||
    (a[i+1] === b[i] && b[i+1] === a[i] && a.slice(i+2) === b.slice(i+2))
}

export const NO_MATCH = 100
/** Меньшее число лучше. Слова разрешено искать в разных полях, например «трек исполнитель». */
export function matcher(query: string, whole = false) {
  const raw = normalize(query)
  const tokens = words(raw)
  const text = tokens.join(' ')
  const variants = raw.length >= 2 && raw.length <= 120 ? altLayouts(query).map(words).filter(v => v.length) : []
  // Для одной буквы нет транслита и опечаток. Достаточно проверить саму
  // букву и границы поля. Не выделяем массивы всех слов во всех названиях.
  if (raw.length === 1 && tokens.length === 1) {
    const exact = new RegExp('^[^\\p{L}\\p{N}]*' + raw + '[^\\p{L}\\p{N}]*$', 'u')
    return (fields: readonly string[]) => {
      let best = NO_MATCH
      for (let i = 0; i < fields.length; i++) {
        if (!fields[i]) continue
        const name = fields[i].toLowerCase().replace(/ё/g, 'е')
        if (!name.includes(raw)) continue
        if (exact.test(name)) return i === 0 ? 0 : 1
        if (!whole) best = 2
      }
      return best
    }
  }
  const roman = tokens.map(latin)
  return (fields: readonly string[]): number => {
    if (!tokens.length) return raw && fields.some(f => normalize(f) === raw) ? 0 : NO_MATCH
    const names = fields.map(f => words(f).join(' '))
    if (names[0] === text) return 0
    if (names.includes(text)) return 1
    const haystack = names.join(' ')
    if (!whole && tokens.every(w => haystack.includes(w))) return 2
    if (raw.length < 2 || raw.length > 120 || tokens.length > 12) return NO_MATCH
    for (const variant of variants) {
      if (names.includes(variant.join(' '))) return 3
    }
    const translit = roman.every(Boolean) && roman.join('').length >= 3 &&
      (cyrillic.test(text) || cyrillic.test(haystack))
    const aliases = translit ? names.map(latin) : []
    if (aliases.includes(roman.join(' '))) return 4
    if (!whole && variants.some(v => v.every(w => haystack.includes(w)))) return 5
    if (!whole && aliases.length && roman.every(w => aliases.some(s => s.includes(w)))) return 6
    if (tokens.length === 1 && names.some(n => !n.includes(' ') && typo(text, n))) return 7
    if (whole && names.length === 1 && tokens.length !== names[0].split(' ').length) return NO_MATCH
    const near = (q: string[], possible: string[]) => {
      const choices = possible.join(' ').split(' ')
      let edits = 0
      return q.every((w, i) => {
        if (whole) return w === choices[i] || (!!choices[i] && ++edits === 1 && typo(w, choices[i]))
        return choices.includes(w) || (++edits === 1 && choices.some(name => typo(w, name)))
      })
    }
    if (near(tokens, names)) return 8
    if (aliases.length && near(roman, aliases)) return 9
    return NO_MATCH
  }
}

/** Внешняя выдача сохраняет найденное провайдером и порядок равных результатов. */
export function orderMatches<T>(items: readonly T[], query: string, fields: (item: T) => string[], local = false): T[] {
  const score = matcher(query)
  const ranked = items.map(item => ({ item, rank: score(fields(item)) }))
  return ranked.filter(x => !local || x.rank !== NO_MATCH).sort((a, b) => a.rank - b.rank).map(x => x.item)
}

export const trackFields = (t: { title: string; artist: string; album?: { title: string } | null }) =>
  [t.title, t.artist, t.album?.title ?? '']
