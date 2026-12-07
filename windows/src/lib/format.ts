// Подписи с числами на языке интерфейса (lib/i18n.svelte.ts): «217 треков, 6 часов 51 мин», «9.4K подписчиков».
import { lang, t, tn } from './i18n.svelte'

/** Форма слова для числа: plural(5, ['трек', 'трека', 'треков']) → 'треков' (на английском — «tracks»). */
export function plural(n: number, forms: [string, string, string]): string {
  return tn(n, forms)
}

export const tracksText = (n: number) => `${n} ${tn(n, ['трек', 'трека', 'треков'])}`

const hoursText = (h: number) => `${h} ${tn(h, ['час', 'часа', 'часов'])}`

/** Длительность списка: «51 мин», «6 часов 51 мин». */
export function durationText(ms: number): string {
  const min = Math.round(ms / 60_000)
  const h = Math.floor(min / 60)
  const m = min % 60
  if (!h) return t('{m} мин', { m })
  return `${hoursText(h)}${m ? ` ${t('{m} мин', { m })}` : ''}`
}

/** Длительность альбома: «20 мин 44 сек», «1 час 3 мин». */
export function durationLong(ms: number): string {
  const s = Math.round(ms / 1000)
  const h = Math.floor(s / 3600)
  const m = Math.floor((s % 3600) / 60)
  const sec = s % 60
  if (h) return `${hoursText(h)}${m ? ` ${t('{m} мин', { m })}` : ''}`
  return `${t('{m} мин', { m })}${sec ? ` ${t('{s} сек', { s: sec })}` : ''}`
}

/** Месяцы в родительном падеже — один ключ словаря на все 12 («мая» отдельно — уже сокращение на главной). */
const MONTHS = 'января|февраля|марта|апреля|мая|июня|июля|августа|сентября|октября|ноября|декабря'

/** Момент (мс) → «ГГГГ-ММ-ДД» по местному времени: срок «до 5 января» — тот день, что у человека на часах, а не в UTC. */
export function localDay(ms: number): string {
  const d = new Date(ms)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

/** «2025-06-20» → «20 июня 2025» (на английском — «June 20, 2025»). */
export function dateLong(iso: string): string {
  // полный ISO со временем («2027-01-05T17:46:21.701Z») — берём только дату, иначе день — NaN и на экран шла сырая строка
  const [y, mo, d] = iso.slice(0, 10).split('-').map(Number)
  const month = t(MONTHS).split('|')[mo - 1]
  if (!y || !month || !d) return iso
  return t('{d} {month} {y}', { d, month, y })
}

const compactFormats = new Map<string, Intl.NumberFormat>()

/** Число коротко, до одной цифры после запятой, на языке Sonar (IOS_COMPACT §4): ru «109,3 тыс.», en «109.3K».
 *  На iPhone то же — `CompactNumber` (`ios/Sonar/Core/Library/ArtistPageCore.swift`). Формат — один на язык. */
export function compact(n: number, l: string = lang()): string {
  let f = compactFormats.get(l)
  if (!f) {
    f = new Intl.NumberFormat(l, { notation: 'compact', maximumFractionDigits: 1 })
    compactFormats.set(l, f)
  }
  return f.format(n)
}
