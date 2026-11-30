// Перевод и транслитерация текста с сервера Sonar (docs/PACK_2.md §3, `POST /api/lyrics/translate`): на сервер уходят только
// строки с текстом (паузы-пустышки не шлём), ответ раскладывается обратно по номерам строк текста. Заголовки вроде
// «[Припев]» сервер сам не переводит — у них перевод пустой. Порт на iPhone — `ios/Sonar/Core/Lyrics/LyricsTranslate.swift`.

export interface ServerLine {
  tr: string
  translit: string | null
}

export interface ServerTranslation {
  lines: ServerLine[]
  /** Переводить нечего (текст уже на этом языке). */
  same: boolean
}

/** Перевод, разложенный по строкам текста: та же длина, что у текста; нет — пустая строка / null. */
export interface Translated {
  tr: string[]
  translit: (string | null)[]
}

/** Строки для запроса и где они стоят в тексте. Пустые и из одних пробелов — мимо. */
export function compact(lines: readonly string[]): { sent: string[]; at: number[] } {
  const sent: string[] = []
  const at: number[] = []
  lines.forEach((text, i) => {
    const s = text.trim()
    if (!s) return
    sent.push(s)
    at.push(i)
  })
  return { sent, at }
}

/** Ответ сервера → по строкам текста. Ответ не той длины — null (не тот текст, перевод не показываем). */
export function expand(r: ServerTranslation, at: readonly number[], total: number): Translated | null {
  if (!Array.isArray(r?.lines) || r.lines.length !== at.length) return null
  const tr: string[] = Array(total).fill('')
  const translit: (string | null)[] = Array(total).fill(null)
  r.lines.forEach((x, k) => {
    const i = at[k]
    tr[i] = typeof x?.tr === 'string' ? x.tr : ''
    translit[i] = typeof x?.translit === 'string' && x.translit.trim() ? x.translit : null
  })
  return { tr, translit }
}

/** Есть ли что показать транслитерацией. */
export const hasTranslit = (t: Translated | null): boolean => !!t?.translit.some((x) => !!x)
