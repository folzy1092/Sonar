import { afterEach, expect, it, vi } from 'vitest'
import { watchOverflow } from './hscroll'

afterEach(() => vi.unstubAllGlobals())

it('shares one measurement per frame, reports final edges, and stops on teardown', () => {
  const frames = new Map<number, FrameRequestCallback>()
  let next = 0
  vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
    frames.set(next, cb)
    return next++
  })
  vi.stubGlobal('cancelAnimationFrame', (id: number) => frames.delete(id))
  const tick = () => {
    const current = [...frames.values()]
    frames.clear()
    current.forEach(cb => cb(0))
  }

  let resize = () => {}
  let mutate = () => {}
  const observeResize = vi.fn()
  const clearResize = vi.fn()
  const clearMutation = vi.fn()
  vi.stubGlobal('ResizeObserver', class {
    constructor(cb: () => void) { resize = cb }
    observe = observeResize
    disconnect = clearResize
  })
  vi.stubGlobal('MutationObserver', class {
    constructor(cb: () => void) { mutate = cb }
    observe() {}
    disconnect = clearMutation
  })

  let extent = 240
  let left = 0
  const readExtent = vi.fn(() => extent)
  const child = {}
  const node = Object.assign(new EventTarget(), { children: [] as object[] })
  Object.defineProperties(node, {
    scrollWidth: { get: readExtent },
    clientWidth: { get: () => 120 },
    scrollLeft: { get: () => left },
  })
  const changed = vi.fn()
  const stop = watchOverflow(node as unknown as HTMLElement, changed)

  node.children.push(child)
  mutate()
  resize()
  node.dispatchEvent(new Event('scroll'))
  expect(frames.size).toBe(1)
  expect(readExtent).not.toHaveBeenCalled()
  expect(observeResize).toHaveBeenLastCalledWith(child)
  tick()
  expect(readExtent).toHaveBeenCalledTimes(1)
  expect(changed).toHaveBeenLastCalledWith(false, true)

  left = 24
  node.dispatchEvent(new Event('scroll'))
  left = 119
  node.dispatchEvent(new Event('scrollend'))
  tick()
  expect(readExtent).toHaveBeenCalledTimes(2)
  expect(changed.mock.calls).toEqual([[false, true], [true, false]])

  extent = 120
  resize()
  tick()
  expect(changed).toHaveBeenLastCalledWith(false, false)

  resize()
  tick()
  expect(changed).toHaveBeenCalledTimes(3)
  resize()
  stop()
  resize()
  mutate()
  node.dispatchEvent(new Event('scroll'))
  expect(frames.size).toBe(0)
  expect(clearResize).toHaveBeenCalled()
  expect(clearMutation).toHaveBeenCalled()
})
