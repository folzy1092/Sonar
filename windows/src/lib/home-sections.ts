export const sections = ['pins', 'friends', 'mixes', 'recap', 'releases', 'similar', 'recent', 'charts'] as const
export type HomeSection = typeof sections[number]
export type HomeLayout = { order: HomeSection[]; hidden: HomeSection[] }

const valid = (value: unknown): HomeSection[] => {
  if (!Array.isArray(value)) return []
  return [...new Set(value.filter((key): key is HomeSection => sections.includes(key)))]
}

/** Старое расположение не теряется, новые разделы добавляются в конец. Скрытые сохраняют своё место. */
export function homeLayout(saved?: unknown): HomeLayout {
  const data = saved as Partial<HomeLayout> | undefined
  const order = valid(data?.order)
  return { order: [...order, ...sections.filter(id => !order.includes(id))], hidden: valid(data?.hidden) }
}

export function shiftSection(layout: HomeLayout, id: HomeSection, step: -1 | 1): HomeLayout {
  const order = [...layout.order]
  const at = order.indexOf(id)
  const target = at + step
  if (at < 0 || target < 0 || target >= order.length) return layout
  order.splice(at, 1)
  order.splice(target, 0, id)
  return { ...layout, order }
}
