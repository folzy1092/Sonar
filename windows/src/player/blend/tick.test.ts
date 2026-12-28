import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { scheduleBlendTick } from './tick'

function setup() {
  const source = {
    offset: { value: 1 }, onended: null as (() => void) | null,
    connect: vi.fn(), disconnect: vi.fn(), start: vi.fn(), stop: vi.fn(),
  }
  const ctx = {
    state: 'running', currentTime: 1, destination: {}, createConstantSource: vi.fn(() => source),
  } as unknown as AudioContext
  const run = vi.fn()
  return { run, source, ctx }
}

beforeEach(() => { vi.useFakeTimers() })
afterEach(() => { vi.useRealTimers() })

it('в фоне получает отсчёт от бесшумного источника, без двойного шага', () => {
  const { run, source, ctx } = setup()
  scheduleBlendTick(run, 50, ctx)
  expect(source.offset.value).toBe(0)
  expect(source.stop).toHaveBeenCalledWith(1.05)
  source.onended!()
  expect(run).toHaveBeenCalledOnce()
  expect(source.disconnect).toHaveBeenCalledOnce()
  vi.advanceTimersByTime(1000)
  expect(run).toHaveBeenCalledOnce()
})

it('при отмене игнорирует уже поставленное событие WebKit', () => {
  const { run, source, ctx } = setup()
  const cancel = scheduleBlendTick(run, 50, ctx)
  const ended = source.onended!
  cancel()
  ended()
  vi.advanceTimersByTime(1000)
  expect(run).not.toHaveBeenCalled()
  expect(source.onended).toBeNull()
  expect(source.disconnect).toHaveBeenCalledOnce()
})

it('оставляет обычный таймер при недоступном аудиоконтексте и других платформах', () => {
  const { run, source, ctx } = setup()
  source.start.mockImplementationOnce(() => { throw Error('interrupted') })
  scheduleBlendTick(run, 50, ctx)
  scheduleBlendTick(run, 50)
  vi.advanceTimersByTime(49)
  expect(run).not.toHaveBeenCalled()
  vi.advanceTimersByTime(1)
  expect(run).toHaveBeenCalledTimes(2)
})
