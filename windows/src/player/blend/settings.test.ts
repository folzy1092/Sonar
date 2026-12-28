import { describe, expect, it } from 'vitest'
import { applyMode, blendSettings, transitionMode } from './settings'

it('настройка выбирает характер, остальные параметры определяет автоматический план', () => {
  expect(blendSettings('echo')).toEqual({
    type: 'echo', timing: { mode: 'auto' }, lengthSec: 10, cutSec: 16, tempoTolPct: 8, keyShift: true,
  })
  expect(blendSettings('invalid').type).toBe('auto')
})

describe('переход между треками', () => {
  it('режим читается из сведения и длины кроссфейда', () => {
    expect(transitionMode(false, 0)).toBe('normal')
    expect(transitionMode(false, 6)).toBe('crossfade')
    expect(transitionMode(true, 0)).toBe('blend')
    expect(transitionMode(true, 4)).toBe('blend')
  })

  it('сведение не обнуляет длину кроссфейда-подстраховки', () => {
    expect(applyMode('blend', 4)).toEqual({ blend: true, crossfade: 4 })
    expect(applyMode('blend', 0)).toEqual({ blend: true, crossfade: 0 })
  })

  it('кроссфейд без длины берёт 6 с, с длиной — оставляет её', () => {
    expect(applyMode('crossfade', 0)).toEqual({ blend: false, crossfade: 6 })
    expect(applyMode('crossfade', 9)).toEqual({ blend: false, crossfade: 9 })
  })

  it('обычный выключает и сведение, и кроссфейд', () => {
    expect(applyMode('normal', 9)).toEqual({ blend: false, crossfade: 0 })
  })

  it('выбор и чтение режима сходятся', () => {
    for (const mode of ['normal', 'crossfade', 'blend'] as const) {
      const r = applyMode(mode, 0)
      expect(transitionMode(r.blend, r.crossfade)).toBe(mode)
    }
  })
})
