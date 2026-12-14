import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { cascade, cascadeAll } from './cascade'

// В тестах нет DOM: подставляем минимальный «узел» с теми полями, что трогает действие
function fakeNode(kids: number) {
  const classes = new Set<string>()
  const children = Array.from({ length: kids }, () => {
    const vars: Record<string, string> = {}
    return { vars, style: { setProperty: (k: string, v: string) => (vars[k] = v) } }
  })
  const node = {
    offsetWidth: 0,
    children,
    classList: {
      add: (c: string) => void classes.add(c),
      remove: (c: string) => void classes.delete(c),
      contains: (c: string) => classes.has(c),
    },
  }
  return { node: node as unknown as HTMLElement, classes, children }
}

describe('cascade', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  it('ставит класс и снимает его через секунду', () => {
    const { node, classes } = fakeNode(3)
    cascade(node)
    expect(classes.has('cascade')).toBe(true)
    expect(classes.has('all')).toBe(false)
    vi.advanceTimersByTime(1000)
    expect(classes.has('cascade')).toBe(false)
  })

  it('при смене ключа запускается заново, при том же ключе — нет', () => {
    const { node, classes } = fakeNode(3)
    const a = cascade(node, 'a')
    vi.advanceTimersByTime(1000)
    a.update('a')
    expect(classes.has('cascade')).toBe(false)
    a.update('b')
    expect(classes.has('cascade')).toBe(true)
  })

  it('cascadeAll: класс all и номера детей в --i', () => {
    const { node, classes, children } = fakeNode(12)
    cascadeAll(node, 'q')
    expect(classes.has('all')).toBe(true)
    expect(classes.has('cascade')).toBe(true)
    expect(children.map((c) => c.vars['--i'])).toEqual(Array.from({ length: 12 }, (_, i) => String(i)))
  })

  it('cascadeAll: после смены ключа номера пересчитываются', () => {
    const { node, children } = fakeNode(2)
    const a = cascadeAll(node, 'q')
    children.forEach((c) => (c.vars['--i'] = 'x'))
    a.update('qq')
    expect(children.map((c) => c.vars['--i'])).toEqual(['0', '1'])
  })
})
