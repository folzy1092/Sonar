export type LibraryDensity = 'compact' | 'normal' | 'spacious'

export function libraryDensity(raw: unknown): LibraryDensity {
  return raw === 'compact' || raw === 'spacious' ? raw : 'normal'
}

function scroller(list: HTMLElement) {
  for (let el: HTMLElement | null = list; el; el = el.parentElement) {
    if (['auto', 'scroll'].includes(getComputedStyle(el).overflowY)) return el
  }
  return null
}

/** Изменение касается только CSS. Узел строки остаётся тем же даже при одинаковых ref.
 * Запоминаем его смещение внутри видимой области. Для двух секций исполнителя
 * с общей прокруткой берём одну верхнюю видимую строку. */
export function setLibraryDensity(root: HTMLElement, value: unknown) {
  const next = libraryDensity(value)
  if (root.dataset.libraryDensity === next) return
  const anchors = new Map<HTMLElement, { row: HTMLElement; offset: number }>()
  for (const list of root.querySelectorAll<HTMLElement>('[data-library-rows]')) {
    const host = scroller(list)
    if (!host || anchors.has(host) || host.scrollTop <= 0) continue
    const viewport = host.getBoundingClientRect()
    for (const row of list.querySelectorAll<HTMLElement>('[data-track-row]')) {
      const rect = row.getBoundingClientRect()
      if (rect.top >= viewport.bottom) break
      if (rect.bottom <= viewport.top || !rect.height) continue
      anchors.set(host, { row, offset: viewport.top - rect.top })
      break
    }
  }
  root.dataset.libraryDensity = next
  for (const [host, { row, offset }] of anchors) {
    const rect = row.getBoundingClientRect()
    host.scrollTop += rect.top - host.getBoundingClientRect().top + Math.min(offset, rect.height - 1)
  }
}
