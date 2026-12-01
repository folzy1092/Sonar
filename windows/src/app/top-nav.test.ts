import { describe, expect, it } from 'vitest'
import { activeTop, isTopStyle, topItems } from './top-nav'

describe('вкладки без боковой панели', () => {
  it('в чёлке пять разделов, в заголовке — без «Поиска»', () => {
    expect(topItems('notch').map((i) => i.page)).toEqual(['home', 'player', 'search', 'library', 'social'])
    expect(topItems('titlebar').map((i) => i.page)).toEqual(['home', 'player', 'library', 'social'])
    expect(topItems('notch').find((i) => i.page === 'social')?.icon).toBe('globe')
  })

  it('вложенные страницы горят своим разделом', () => {
    const items = topItems('titlebar')
    expect(activeTop('playlist', items)).toBe('library')
    expect(activeTop('user', items)).toBe('social')
    expect(activeTop('mix', items)).toBe('home')
    expect(activeTop('search', items)).toBeNull()        // в заголовке поиска-вкладки нет
    expect(activeTop('search', topItems('notch'))).toBe('search')
    expect(activeTop('profile', items)).toBeNull()
  })

  it('стили без боковой панели', () => {
    expect(isTopStyle('notch') && isTopStyle('titlebar')).toBe(true)
    expect(isTopStyle('sonar') || isTopStyle('floating')).toBe(false)
  })
})
