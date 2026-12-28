import { describe, expect, it } from 'vitest'
import { demoLines, lineSeconds, lyricFrame } from './karaoke-demo'

describe('караоке на главной', () => {
  const lines = demoLines(['One two three', 'A long second line', 'Ending'])
  it('заливает последовательно, не теряет слова и ждёт конца строки', () => {
    expect(lines[0].map(w => w.text)).toEqual(['One', 'two', 'three'])
    const middle = lines[0][1]
    const fills = lyricFrame(lines, middle.time + middle.duration / 2).fills
    expect(fills[0]).toBe(1)
    expect(fills[1]).toBeCloseTo(.5)
    expect(fills[2]).toBe(0)
    expect(lyricFrame(lines, lineSeconds - .1).fills).toEqual([1,1,1])
  })
  it('переходит к новой строке и при повторе сбрасывает общее время', () => {
    expect(lyricFrame(lines, lineSeconds).index).toBe(1)
    const end = lyricFrame(lines, 3 * lineSeconds - .01)
    expect(end.index).toBe(2)
    expect(end.fills).toEqual([1])
    expect(lyricFrame(lines, end.total)).toEqual(lyricFrame(lines, 0))
  })
})
