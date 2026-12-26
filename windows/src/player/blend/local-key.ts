import { KEY_CONF_MIN, keyOfChroma } from './key'
import type { Bars } from './structure'

/** Хрома уже посчитана для фраз. Сохраняем только номер и уверенность окна из четырёх тактов. */
export function tonalWindows(chroma: Float32Array[]) {
  const localKey: number[] = [], localKeyConf: number[] = []
  for (let i = 0; i < chroma.length; i++) {
    const sum = new Array<number>(12).fill(0)
    if (chroma[i].some(v => v > 0)) {
      for (let j = Math.max(0, i - 2); j < Math.min(chroma.length, i + 2); j++)
        for (let k = 0; k < sum.length; k++) sum[k] += chroma[j][k]
    }
    const { key, keyConf } = keyOfChroma(sum)
    localKey.push(key ?? -1)
    localKeyConf.push(Math.round(keyConf * 100))
  }
  return { localKey, localKeyConf }
}

/** Отдельное явное изменение тональности внутри наложения запрещает сдвиг.
 * Пустая часть окна не подтверждает соседнюю тональность. */
export function overlapKey(bars: Bars, first: number, count: number): number | null {
  const { localKey, localKeyConf } = bars
  if (!localKey || !localKeyConf) return null
  let known = 0
  let result: number | null = null
  for (let i = first; i < Math.min(first + count, localKey.length); i++) {
    const key = localKey[i]
    if (key < 0 || localKeyConf[i] < 100 * KEY_CONF_MIN) continue
    if (result !== null && key !== result) return null
    result = key
    known++
  }
  return known >= Math.max(2, Math.ceil(2 * count / 3)) ? result : null
}
