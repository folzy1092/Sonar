// «В мои плейлисты» и «Сохранить очередь» (COMMUNITY Э10): имя копии и что сохранять из очереди — чистые правила.
// Те же правила — iPhone `Core/Library/PlaylistCopy.swift`, общий пример `playlist-copy.fixture.json`: **менять в обоих местах**.

/** Предел длины названия плейлиста — как у iPhone (`PlaylistMath.maxName`), чтобы копия звалась одинаково. */
export const NAME_MAX = 100
/** Больше треков в сохранённую очередь не берём. */
export const QUEUE_MAX = 1000

const norm = (s: string) => s.trim().toLocaleLowerCase()

/** Название с хвостом: длинное начало обрезается так, чтобы хвост влез целиком (по символам, не по байтам). */
function withTail(name: string, tail: string, max: number): string {
  const room = Math.max(0, max - [...tail].length)
  const head = [...name.trim()].slice(0, room).join('').trimEnd()
  return head + tail
}

const escape = (s: string) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')

/** Имя копии: «Ночь (копия)», занято — «Ночь (копия 2)», «(копия 3)»… Сравнение без учёта регистра и пробелов по краям.
 *  Копия копии не обрастает хвостами: «Ночь (копия)» → «Ночь (копия 2)», а не «Ночь (копия) (копия)». */
export function copyName(name: string, taken: Iterable<string>, word = 'копия', max = NAME_MAX): string {
  const busy = new Set([...taken].map(norm))
  name = name.trim().replace(new RegExp(` \\(${escape(word)}(?: \\d+)?\\)$`, 'i'), '')
  for (let n = 1; ; n++) {
    const candidate = withTail(name, n === 1 ? ` (${word})` : ` (${word} ${n})`, max)
    if (!busy.has(norm(candidate))) return candidate
  }
}

/** Свободное имя без слова «копия»: «Очередь · 1 дек», занято — «Очередь · 1 дек (2)», «(3)»… */
export function freeName(name: string, taken: Iterable<string>, max = NAME_MAX): string {
  const busy = new Set([...taken].map(norm))
  for (let n = 1; ; n++) {
    const candidate = n === 1 ? withTail(name, '', max) : withTail(name, ` (${n})`, max)
    if (!busy.has(norm(candidate))) return candidate
  }
}

/** Что сохранить из очереди: вся сессия в порядке игры (сыгранные, текущий, следующие, похожие автоплея),
 *  один и тот же трек два раза подряд — один раз, не больше `QUEUE_MAX`. */
export function queueTracks<T extends { ref: string }>(tracks: readonly T[], order: readonly number[], max = QUEUE_MAX): T[] {
  const out: T[] = []
  for (const i of order) {
    const t = tracks[i]
    if (!t || out.at(-1)?.ref === t.ref) continue
    out.push(t)
    if (out.length >= max) break
  }
  return out
}

/** Откуда очередь — первая часть имени: Sonar Mix, подборка («Похоже на «…»») или просто «Очередь». */
export type QueueOrigin = { kind: 'wave' } | { kind: 'mix'; title: string } | { kind: 'queue' }

export function queueOrigin(context: string | null, contextTitle: string | null): QueueOrigin {
  if (context === 'wave') return { kind: 'wave' }
  if (context?.startsWith('mix:') && contextTitle?.trim()) return { kind: 'mix', title: contextTitle.trim() }
  return { kind: 'queue' }
}

/** «<откуда> · 1 дек»: дата — день и короткий месяц на языке интерфейса, без точки в конце сокращения. */
export function queueName(origin: string, date: Date, locale: string): string {
  const day = new Intl.DateTimeFormat(locale, { day: 'numeric', month: 'short' }).format(date).replace(/\.$/, '')
  return `${origin} · ${day}`
}
