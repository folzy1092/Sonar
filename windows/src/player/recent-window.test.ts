import { describe, expect, it } from 'vitest'
import { recentWindow } from './recent-window'

describe('recentWindow — окно очереди для короткой памяти', () => {
  it('сыгранные из очереди, текущий и 2 следующих', () => {
    const q = ['a', 'b', 'c', 'd', 'e', 'f', 'g']
    expect(recentWindow(q, 3, ['x', 'a', 'b', 'b', 'c', 'd'])).toEqual({ queue: ['a', 'b', 'c', 'd', 'e', 'f'], pos: 3 })
  })
  it('у конца очереди следующих меньше', () => {
    expect(recentWindow(['a', 'b'], 1, ['a', 'b'])).toEqual({ queue: ['a', 'b'], pos: 1 })
  })
  it('нет текущего — пусто', () => {
    expect(recentWindow([], 0, ['a'])).toEqual({ queue: [], pos: 0 })
  })
  it('сыгранный, стоящий и после текущего, не теряется', () => {
    expect(recentWindow(['a', 'b', 'c', 'd'], 1, ['a', 'b', 'c', 'b'])).toEqual({ queue: ['a', 'c', 'b', 'c', 'd'], pos: 2 })
  })
})
