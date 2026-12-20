import { afterEach, describe, expect, it, vi } from 'vitest'
import { DAYPART_TEXT, daypart, recentColumns, recentLayout, watchLocalHour } from './home-clock'

describe('местное время Главной', () => {
  afterEach(() => vi.useRealTimers())
  it.each([
    ['04:59', 'Доброй ночи'], ['05:00', 'Доброе утро'], ['11:59', 'Доброе утро'],
    ['12:00', 'Добрый день'], ['17:59', 'Добрый день'], ['18:00', 'Добрый вечер'],
    ['22:59', 'Добрый вечер'], ['23:00', 'Доброй ночи'], ['23:59', 'Доброй ночи'], ['00:00', 'Доброй ночи'],
  ])('%s → %s', (clock, hello) => {
    const local = new Date(`2026-12-17T${clock}:00`)
    expect(DAYPART_TEXT[daypart(local.getHours())].hello).toBe(hello)
  })
  it('переходит границу, останавливается в фоне и перечитывает часы после сна', () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date(2026, 11, 17, 4, 59, 59, 999))
    const doc = Object.assign(new EventTarget(), { hidden: false })
    const win = Object.assign(new EventTarget(), { setTimeout, clearTimeout })
    const read = vi.fn()
    const stop = watchLocalHour(read, doc as Document, win as unknown as Window & typeof globalThis)
    expect(read).toHaveBeenLastCalledWith(4)
    vi.advanceTimersByTime(1)
    expect(read).toHaveBeenLastCalledWith(5)
    doc.hidden = true
    doc.dispatchEvent(new Event('visibilitychange'))
    expect(vi.getTimerCount()).toBe(0)
    vi.setSystemTime(new Date(2026, 11, 18, 19, 5))
    doc.hidden = false
    doc.dispatchEvent(new Event('visibilitychange'))
    expect(read).toHaveBeenLastCalledWith(19)
    vi.setSystemTime(new Date(2026, 11, 18, 10, 5))
    win.dispatchEvent(new Event('focus'))
    expect(read).toHaveBeenLastCalledWith(10)
    stop()
    expect(vi.getTimerCount()).toBe(0)
    expect(read).toHaveBeenCalledTimes(4)
  })
})

describe('видимая очередь недавних', () => {
  it('only changes the reactive column value at a layout breakpoint', () => {
    const widths = Array.from({ length: 240 }, (_, i) => 600 + i)
    expect(new Set(widths.map(width => recentColumns(width)))).toEqual(new Set([2]))
    expect(recentColumns(855)).toBe(2)
    expect(recentColumns(856)).toBe(3)
  })

  it.each([
    [0, 1000, 3, 0, 0], [1, 2000, 6, 1, 1], [41, 270, 1, 30, 5], [41, 568, 2, 30, 5],
    [13, 1144, 4, 13, 4], [41, 2200, 6, 30, 5],
  ])('%i треков, ширина %i', (count, width, columns, visible, rows) => {
    expect(recentLayout(count, width)).toEqual({ columns, visible, rows })
  })
})
