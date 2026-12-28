import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { MacIdleAudio } from './mac-idle'

function fixture() {
  let playing = false
  const ctx = {
    state: 'running',
    resume: vi.fn(async () => { ctx.state = 'running' }),
    suspend: vi.fn(async () => { ctx.state = 'suspended' }),
  }
  const idle = new MacIdleAudio(ctx as unknown as AudioContext, () => playing)
  return { ctx, idle, play(on: boolean) { playing = on; idle.refresh() } }
}

beforeEach(() => { vi.useFakeTimers() })
afterEach(() => { vi.useRealTimers() })

it('останавливает граф в покое, оставляя переход между деками без паузы', async () => {
  const { play, ctx } = fixture()
  play(true)
  await vi.advanceTimersByTimeAsync(6000)
  play(false)
  await vi.advanceTimersByTimeAsync(3600)
  play(true)
  await vi.advanceTimersByTimeAsync(6000)
  expect(ctx.suspend).not.toHaveBeenCalled()
  play(false)
  await vi.advanceTimersByTimeAsync(4000)
  expect(ctx.suspend).toHaveBeenCalledTimes(1)
  play(true)
  expect(ctx.state).toBe('running')
})

it('держит контекст до последнего предпрослушивания и допускает повторную отмену', async () => {
  const { ctx, idle } = fixture()
  const stereo = new AbortController(), blend = new AbortController()
  await vi.advanceTimersByTimeAsync(4100)
  expect(ctx.state).toBe('suspended')
  idle.preview(stereo.signal)
  idle.preview(blend.signal)
  stereo.abort()
  stereo.abort()
  idle.preview(stereo.signal)
  await vi.advanceTimersByTimeAsync(10000)
  expect(ctx.state).toBe('running')
  blend.abort()
  await vi.advanceTimersByTimeAsync(4100)
  expect(ctx.state).toBe('suspended')
})

it('запуск во время suspend не оставляет звук на паузе', async () => {
  const { ctx, play } = fixture()
  let complete!: () => void
  ctx.suspend.mockImplementationOnce(async () => {
    await new Promise<void>(resolve => { complete = resolve })
    ctx.state = 'suspended'
  })
  await vi.advanceTimersByTimeAsync(4000)
  play(true)
  complete()
  await vi.advanceTimersByTimeAsync(0)
  expect(ctx.state).toBe('running')
})

it('не вызывает Web Audio после уничтожения и не повторяет неудачную попытку в цикле', async () => {
  const { ctx, idle } = fixture()
  ctx.suspend.mockRejectedValueOnce(new Error('unavailable'))
  await vi.advanceTimersByTimeAsync(20000)
  expect(ctx.suspend).toHaveBeenCalledTimes(1)
  idle.refresh()
  idle.dispose()
  idle.refresh()
  await vi.advanceTimersByTimeAsync(5000)
  expect(ctx.suspend).toHaveBeenCalledTimes(1)
})
