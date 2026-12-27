import { expect, it } from 'vitest'
import { homeLayout, sections, shiftSection } from './home-sections'

it('K01 · сохраняет порядок, пропускает мусор и дополняет старый профиль', () => {
  const layout = homeLayout({order:['recent', 'charts','charts', 'gone'], hidden:['mixes', 'gone', 'mixes']})
  expect(layout.order).toEqual(['recent','charts',...sections.slice(0,-2)])
  expect(layout.hidden).toEqual(['mixes'])
  expect(homeLayout({order:4, hidden:null})).toEqual(homeLayout())
})

it('K01 · возврат видимости не сбрасывает место, края и исходное состояние устойчивы', () => {
  const initial = homeLayout({hidden:['friends']})
  const first = shiftSection(initial, 'friends', -1)
  expect(first.order[0]).toBe('friends')
  expect(first.hidden).toEqual(['friends'])
  expect(shiftSection(first,'friends',-1)).toBe(first)
  expect(shiftSection(first,'charts',1)).toBe(first)
  expect(homeLayout({ ...first, hidden:[] }).order).toEqual(first.order)
  expect(homeLayout().order).toEqual(sections)
})
