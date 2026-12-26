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

function precise(startX = 100) {
  const owner = new EventTarget()
  let captured = 0
  const input = Object.assign(new EventTarget(), {
    ownerDocument: { defaultView: owner }, disabled: false, step: '250', value: '10000', max: '100000',
    focus: vi.fn(), getBoundingClientRect: () => ({ left: 0, width: 1000 }),
    setPointerCapture: (id: number) => { captured = id },
    releasePointerCapture: () => { captured = 0 }, hasPointerCapture: (id: number) => captured === id,
  }) as unknown as HTMLInputElement
  const precision = vi.fn(), preview = vi.fn(), seek = vi.fn()
  let source = 'a'
  const action = seekRange(input, {
    source, liveSource: () => source, position: () => 10000, preview, seek, precision,
  })
  const at = (type: string, x: number, y: number, id = 1) => {
    const target = type === 'pointerdown' || type === 'lostpointercapture' ? input : owner
    target.dispatchEvent(Object.assign(new Event(type, { cancelable: true }), {
      pointerId: id, clientX: x, clientY: y, isPrimary: true, button: 0,
    }))
  }
  at('pointerdown', startX, 0)
  return { owner, input, precision, preview, seek, at, action, switchTrack: () => { source = 'b' } }
}

describe('Точная перемотка', () => {
  it('меняет масштаб по расстоянию без скачка времени и возвращает клавиатурный шаг', () => {
    const s = precise()
    s.at('pointermove', 200, 0)
    s.at('pointermove', 200, -60)
    expect(s.preview).toHaveBeenLastCalledWith(20000)
    expect(s.precision).toHaveBeenLastCalledWith(4)
    s.at('pointermove', 210, -60)
    s.at('pointermove', 211, 90)
    expect(s.precision).toHaveBeenLastCalledWith(10)
    expect(s.preview).toHaveBeenLastCalledWith(20260)
    s.at('pointermove', 211, 0)
    s.at('pointerup', 500, 0, 2)
    expect(s.seek).not.toHaveBeenCalled()
    s.at('pointerup', 211, 0)
    s.input.dispatchEvent(new Event('change'))
    expect(s.seek.mock.calls).toEqual([[20260]])
    expect(s.input.step).toBe('250')
    expect(s.precision).toHaveBeenLastCalledWith(1)
    expect(s.preview).toHaveBeenLastCalledWith(null)
    s.action.destroy()
  })
  it.each(['pointercancel', 'lostpointercapture', 'blur', 'Escape', 'source', 'duration', 'destroy'])('отмена через %s не меняет позицию', how => {
    const s = precise()
    s.at('pointermove', 900, 80)
    if (how === 'Escape') s.input.dispatchEvent(Object.assign(new Event('keydown'), { key: how }))
    else if (how === 'blur') s.owner.dispatchEvent(new Event('blur'))
    else if (how === 'source') s.switchTrack()
    else if (how === 'duration') s.input.max = '120000'
    else if (how === 'destroy') s.action.destroy()
    else s.at(how, 500, 0)
    s.at('pointerup', 980, 86)
    s.input.dispatchEvent(new Event('change'))
    expect(s.seek).not.toHaveBeenCalled()
    expect(s.preview).toHaveBeenLastCalledWith(null)
    expect(s.input.step).toBe('250')
    if (how !== 'destroy') expect(s.input.value).toBe('10000')
    s.action.destroy()
  })
  it('достигает края даже после захвата на 5 пикселей левее ручки', () => {
    const s = precise(95)
    s.at('pointerup', 0, 0)
    expect(s.seek.mock.calls).toEqual([[0]])
    s.action.destroy()
  })
  it('ограничивает время обоими краями и сразу реагирует на обратное движение', () => {
    const s = precise()
    s.at('pointermove', -300, 0)
    expect(s.preview).toHaveBeenLastCalledWith(0)
    s.at('pointermove', -290, 0)
    expect(s.preview).toHaveBeenLastCalledWith(0)
    s.at('pointermove', 10, 0)
    expect(s.preview).toHaveBeenLastCalledWith(1000)
    s.at('pointerup', 1500, 0)
    expect(s.seek.mock.calls).toEqual([[100000]])
    s.action.destroy()
  })
})
