import { afterEach, describe, expect, it, vi } from 'vitest'
import { seekRange } from './seek-range'

function setup() {
  const owner = new EventTarget()
  const input = Object.assign(new EventTarget(), {
    ownerDocument: { defaultView: owner }, disabled: false, value: '17000',
  }) as unknown as HTMLInputElement
  Object.defineProperty(input, 'valueAsNumber', { get: () => Number(input.value) })
  let source = 'a'
  let position = 17_000
  const preview = vi.fn<(ms: number | null) => void>()
  const seek = vi.fn<(ms: number) => void>()
  const options = () => ({ source, liveSource: () => source, position: () => position, preview, seek })
  const action = seekRange(input, options())
  function pointer(type: string, target: EventTarget = input, id = 1) {
    target.dispatchEvent(Object.assign(new Event(type), { pointerId: id, isPrimary: true, button: 0 }))
  }
  const drag = (ms: number) => {
    input.value = String(ms)
    input.dispatchEvent(new Event('input'))
  }
  const commit = () => input.dispatchEvent(new Event('change'))
  return { action, input, owner, preview, seek, pointer, drag, commit,
    swap: (update = true) => { source = 'b'; position = 8_000; if (update) action.update(options()) } }
}

afterEach(() => vi.useRealTimers())

describe('нативная перемотка', () => {
  it('отпускание вне ползунка не мешает нативному change: один запрос, без запроса во время drag', () => {
    vi.useFakeTimers()
    const s = setup()
    s.pointer('pointerdown')
    s.drag(45_000)
    expect(s.preview).toHaveBeenLastCalledWith(45_000)
    expect(s.seek).not.toHaveBeenCalled()
    s.pointer('pointerup', s.owner)
    s.commit()
    vi.runAllTimers()
    expect(s.preview).toHaveBeenLastCalledWith(null)
    expect(s.seek.mock.calls).toEqual([[45_000]])
  })

  it('pointercancel возвращает фактическое время, не отправляет seek даже с запоздалым change', () => {
    vi.useFakeTimers()
    const s = setup()
    s.pointer('pointerdown')
    s.drag(45_000)
    s.pointer('pointercancel', s.owner)
    s.commit()
    expect(s.preview.mock.calls).toEqual([[45_000], [null]])
    expect(s.input.value).toBe('17000')
    expect(s.seek).not.toHaveBeenCalled()
  })

  it('смена источника отменяет предпросмотр; старое отпускание не перематывает новый трек', () => {
    vi.useFakeTimers()
    const s = setup()
    s.pointer('pointerdown')
    s.drag(45_000)
    s.swap()
    s.drag(42_000)
    s.pointer('pointerup', s.owner)
    s.commit()
    expect(s.preview.mock.calls).toEqual([[45_000], [null]])
    expect(s.input.value).toBe('8000')
    expect(s.seek).not.toHaveBeenCalled()
    s.pointer('pointerdown')
    s.drag(16_000)
    s.commit()
    expect(s.seek.mock.calls).toEqual([[16_000]])
  })

  it('change до реактивного update не может перемотать уже сменившийся источник', () => {
    const s = setup()
    s.pointer('pointerdown')
    s.drag(45_000)
    s.swap(false)
    s.commit()
    expect(s.input.value).toBe('8000')
    expect(s.seek).not.toHaveBeenCalled()
  })

  it('быстрый второй жест не теряет предпросмотр, даже если у первого не было change', () => {
    vi.useFakeTimers()
    const s = setup()
    s.pointer('pointerdown')
    s.drag(45_000)
    s.pointer('pointerup', s.owner)
    s.pointer('pointerdown')
    s.drag(59_000)
    vi.runAllTimers()
    expect(s.preview).toHaveBeenLastCalledWith(59_000)
    s.commit()
    expect(s.seek.mock.calls).toEqual([[59_000]])
  })

  it('клавиатура работает без pointerdown; размонтирование очищает активный предпросмотр', () => {
    vi.useFakeTimers()
    const s = setup()
    s.drag(17_250)
    s.commit()
    s.pointer('pointerdown')
    s.drag(36_000)
    s.pointer('pointerup', s.owner)
    s.action.destroy()
    vi.runAllTimers()
    expect(s.preview).toHaveBeenLastCalledWith(null)
    expect(s.seek.mock.calls).toEqual([[17_250]])
  })
})
