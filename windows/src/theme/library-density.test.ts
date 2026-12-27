import { describe, it, expect, vi, afterEach } from 'vitest'
import { libraryDensity, setLibraryDensity } from './library-density'

afterEach(() => vi.unstubAllGlobals())

describe('плотность библиотеки', () => {
  it('не меняет исходный вид без явного выбора', () => {
    for (const raw of [undefined, '', false, 1, 'unknown', 'normal']) expect(libraryDensity(raw)).toBe('normal')
    expect(libraryDensity('compact')).toBe('compact')
    expect(libraryDensity('spacious')).toBe('spacious')
  })

  it('сохраняет второе вхождение с тем же ref и видимый отступ при смене плотности', () => {
    vi.stubGlobal('getComputedStyle', () => ({ overflowY: 'auto' }))
    const dataset = { libraryDensity: 'normal' }
    const list = {
      scrollTop: 61, getBoundingClientRect: () => ({ top: 200, bottom: 520 }),
      querySelectorAll: () => [0,1,2].map(i => ({
        ref: 'sc:1',
        getBoundingClientRect: () => {
          const height = dataset.libraryDensity === 'normal' ? 56 : 48
          const top = 200 + height * i - list.scrollTop
          return { top, bottom: top + height, height }
        },
      })),
    }
    const root = { dataset, querySelectorAll: () => [list] } as unknown as HTMLElement
    setLibraryDensity(root, 'compact')
    expect(list.scrollTop).toBe(53)
    setLibraryDensity(root, 'normal')
    expect(list.scrollTop).toBe(61)
  })
})
