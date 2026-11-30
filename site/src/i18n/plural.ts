// Правило множественного числа отдельно от словарей: его берут и скрипты страниц, которым весь словарь не нужен.

/** Языки с двумя формами множественного числа. */
const TWO_FORMS: ReadonlySet<string> = new Set(['en', 'es', 'de'])

/**
 * Номер формы множественного числа: en / es / de — две формы, ru / uk — три (1 / 2–4 / 5+), pl — три по
 * польскому правилу (1 / 2–4 кроме 12–14 / остальное: 21, 31… — уже «5+»).
 */
export function pluralIndex(lang: string, n: number): number {
  const abs = Math.abs(n)
  if (TWO_FORMS.has(lang)) return abs === 1 ? 0 : 1
  if (lang === 'pl') {
    if (abs === 1) return 0
    const d = abs % 10
    const h = abs % 100
    return d >= 2 && d <= 4 && (h < 12 || h > 14) ? 1 : 2
  }
  const mod10 = abs % 10
  const mod100 = abs % 100
  if (mod10 === 1 && mod100 !== 11) return 0
  if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) return 1
  return 2
}

/** Форма из строки «трек|трека|треков» (уже переведённой) для числа `n`. */
export function pluralForm(lang: string, n: number, forms: string): string {
  const list = forms.split('|')
  return list[Math.min(pluralIndex(lang, n), list.length - 1)]
}
