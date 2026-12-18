import { describe, expect, it } from 'vitest'
import { enabledFrom, selectKey, startIndex, type SelectKeyState } from './sonar-select'

const st = (p: Partial<SelectKeyState>): SelectKeyState => ({ open: true, active: 0, selected: 0, disabled: [false, false, false], ...p })

describe('SonarSelect: клавиатура', () => {
  it('доступный пункт ищется в нужную сторону, без круга', () => {
    expect(enabledFrom([false, true, false], 1, 1)).toBe(2)
    expect(enabledFrom([false, true, false], 1, -1)).toBe(0)
    expect(enabledFrom([true, true], 0, 1)).toBe(-1)
    expect(enabledFrom([false, false], 2, 1)).toBe(-1)
  })
  it('открытие начинается с выбранного, недоступный выбранный — с первого доступного', () => {
    expect(startIndex([false, false, false], 2)).toBe(2)
    expect(startIndex([true, false, true], 2)).toBe(1)
    expect(startIndex([false, false], -1)).toBe(0)
  })
  it('закрыт: стрелки открывают на выбранном, прочие клавиши не наши', () => {
    expect(selectKey('ArrowDown', st({ open: false, active: -1, selected: 1 }))).toEqual({ type: 'open', active: 1 })
    expect(selectKey('ArrowUp', st({ open: false, active: -1, selected: 2 }))).toEqual({ type: 'open', active: 2 })
    expect(selectKey('Enter', st({ open: false }))).toBeNull()
    expect(selectKey('Escape', st({ open: false }))).toBeNull()
    expect(selectKey('ArrowDown', st({ open: false, disabled: [true, true, true] }))).toBeNull()
  })
  it('стрелки перепрыгивают недоступные и стоят на краю', () => {
    const disabled = [false, true, false]
    expect(selectKey('ArrowDown', st({ active: 0, disabled }))).toEqual({ type: 'move', active: 2 })
    expect(selectKey('ArrowUp', st({ active: 2, disabled }))).toEqual({ type: 'move', active: 0 })
    expect(selectKey('ArrowDown', st({ active: 2, disabled }))).toEqual({ type: 'move', active: 2 })
    expect(selectKey('ArrowUp', st({ active: 0 }))).toEqual({ type: 'move', active: 0 })
  })
  it('Home / End — к первому и последнему доступному', () => {
    const disabled = [true, false, false, true]
    expect(selectKey('Home', st({ active: 2, disabled }))).toEqual({ type: 'move', active: 1 })
    expect(selectKey('End', st({ active: 1, disabled }))).toEqual({ type: 'move', active: 2 })
  })
  it('без фокуса на пункте первая стрелка встаёт на выбранный', () => {
    expect(selectKey('ArrowDown', st({ active: -1, selected: 1 }))).toEqual({ type: 'move', active: 1 })
  })
  it('Enter и пробел выбирают пункт под фокусом, недоступный — нет', () => {
    expect(selectKey('Enter', st({ active: 2 }))).toEqual({ type: 'choose', index: 2 })
    expect(selectKey(' ', st({ active: 1 }))).toEqual({ type: 'choose', index: 1 })
    expect(selectKey('Enter', st({ active: 1, disabled: [false, true, false] }))).toBeNull()
  })
  it('Escape закрывает с возвратом фокуса, Tab — без', () => {
    expect(selectKey('Escape', st({}))).toEqual({ type: 'close', focus: true })
    expect(selectKey('Tab', st({}))).toEqual({ type: 'close', focus: false })
    expect(selectKey('a', st({}))).toBeNull()
  })
})
