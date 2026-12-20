import { afterEach, expect, it, vi } from 'vitest'
import { hscroll } from './hscroll'

afterEach(() => vi.unstubAllGlobals())

it('scrolls an overflowing Home row; returns both edges, a short row, zoom and trackpad gestures to the browser', () => {
  let frame: FrameRequestCallback | undefined, left = 0
  vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => { frame = cb; return 1 })
  vi.stubGlobal('cancelAnimationFrame', () => { frame = undefined })
  const node = Object.assign(new EventTarget(), { clientWidth: 250, scrollWidth: 750 })
  // Whole-pixel scrolling, as on some displays. The ramp must reach its target and stop requesting frames.
  Object.defineProperty(node, 'scrollLeft', { get: () => left, set: (x: number) => { left = Math.round(x) } })
  const run = hscroll(node as unknown as HTMLElement, { wheel: true })
  const wheel = (y: number, overrides: Record<string, unknown> = {}) => {
    const event = Object.assign(new Event('wheel', { cancelable: true }), { deltaY: y, deltaX: 0, deltaMode: 0 }, overrides)
    node.dispatchEvent(event)
    return event.defaultPrevented
  }
  function settle() {
    for (let k = 0; frame && k < 100; k++) { const next = frame; frame = undefined; next(0) }
    expect(frame).toBeUndefined()
  }
  expect(wheel(-1)).toBe(false)
  for (const flags of [{ ctrlKey: true }, { metaKey: true }, { deltaX: 120 }]) expect(wheel(20, flags)).toBe(false)
  expect(wheel(10, { deltaMode: 1 })).toBe(true); settle(); expect(left).toBe(480)
  expect(wheel(1, { deltaMode: 2 })).toBe(true); settle(); expect(left).toBe(500)
  expect(wheel(100)).toBe(false)
  expect(wheel(-500)).toBe(true); settle(); expect(left).toBe(0)
  node.scrollWidth = node.clientWidth
  expect(wheel(120)).toBe(false)
  run.destroy()
  node.scrollWidth += 500
  expect(wheel(120)).toBe(false)
})
