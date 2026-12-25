import { describe, expect, it } from 'vitest'
import { scaleShortcut } from './window-scale'
const key = (key: string, ctrlKey = true) => ({key, ctrlKey, altKey:false, metaKey:false, isComposing:false, defaultPrevented:false})
describe('single scale keyboard', () => {
  it('steps and resets with the existing profile percentages', () => {
    expect(scaleShortcut(key('+'),100)).toBe(110)
    expect(scaleShortcut(key('='),110)).toBe(125)
    expect(scaleShortcut(key('-'), 100)).toBe(90)
    expect(scaleShortcut(key('-'),75)).toBe(75)
    expect(scaleShortcut(key('0'),125)).toBe(100)
  })
  it('leaves normal typing, composition and other shortcuts intact', () => {
    expect(scaleShortcut(key('+',false),100)).toBeUndefined()
    expect(scaleShortcut({...key('='), altKey:true},100)).toBeUndefined()
    expect(scaleShortcut({...key('='), isComposing:true},100)).toBeUndefined()
    expect(scaleShortcut(key('k'),100)).toBeUndefined()
  })
})
