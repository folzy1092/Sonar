/** Что под текущей строкой песни в режиме клипа (ClipLines): транслитерация и перевод строки через « · », а если их нет
 *  (выключены или не пришли) — следующая строка песни. В трёхстрочном виде перевод выводится рядом с текущей строкой, под ней — следующая строка песни. */
export interface SecondLine {
  text: string
  /** Это перевод / транслитерация, а не следующая строка. */
  sub: boolean
}

export function lineSub(line: string | undefined, translit: string | null | undefined, translation: string | null | undefined): string {
  if (!line?.trim()) return ''
  return [translit, translation].filter(Boolean).join(' · ')
}

export function secondLine(current: number, sub: string, nextText: string): SecondLine {
  if (current >= 0 && sub) return { text: sub, sub: true }
  return { text: nextText, sub: false }
}
