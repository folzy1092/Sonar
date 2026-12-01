import { describe, expect, it } from 'vitest'
import { addedKeys, freshIn } from './fresh-rows'

describe('fresh-rows', () => {
  it('только новые ключи, по порядку появления', () => {
    const added = addedKeys(['a', 'b', 'c'], ['x', 'a', 'b', 'y', 'x'])
    expect([...added]).toEqual([
      ['x', 0],
      ['y', 1],
    ])
    expect(addedKeys(['a'], ['a']).size).toBe(0)
  })

  it('старые строки — без перехода', () => {
    const node = {} as Element
    expect(freshIn(node, { fresh: new Map(), key: 'a' }).duration).toBe(0)
  })
})
