import { describe, expect, it, vi } from 'vitest'
import { Leveler, AFTER_HOLD_TAU_SEC, gainFor, gainTauSec, MAX_GAIN_DB, MIN_GAIN_DB, rmsDb, smooth, TARGET_DB, tauFor } from './leveler'

describe('нормализация громкости', () => {
  it('приостанавливает замеры без изменения уровня и не умножает таймеры', () => {
    vi.useFakeTimers()
    try {
      const reset = vi.fn()
      const leveler = new Leveler({
        createGain: () => ({ connect() {}, gain: { setTargetAtTime: reset } }),
        createAnalyser: () => ({}), currentTime: 7,
      } as unknown as AudioContext)
      leveler.setEnabled(true, false)
      expect(vi.getTimerCount()).toBe(0)
      for (let i = 0; i < 20; i++) {
        leveler.setEnabled(true, true)
        leveler.setEnabled(true, true)
        expect(vi.getTimerCount()).toBe(1)
        leveler.setEnabled(true, false)
        expect(vi.getTimerCount()).toBe(0)
      }
      expect(leveler.enabled).toBe(true)
      expect(reset).not.toHaveBeenCalled()
      leveler.setEnabled(false)
      expect(reset).toHaveBeenCalledWith(1, 7, 0.4)
    } finally { vi.useRealTimers() }
  })

  it('тихое поднимает, громкое опускает, с пределами', () => {
    expect(gainFor(TARGET_DB)).toBe(0)
    expect(gainFor(TARGET_DB - 4)).toBe(4)
    expect(gainFor(-60)).toBe(MAX_GAIN_DB)
    expect(gainFor(0)).toBe(MIN_GAIN_DB)
  })
  it('RMS синуса амплитуды 1 — около −3 дБ, тишина — минус бесконечность', () => {
    const sine = Float32Array.from({ length: 4800 }, (_, i) => Math.sin((2 * Math.PI * 440 * i) / 48000))
    expect(rmsDb(sine)).toBeCloseTo(-3.01, 1)
    expect(rmsDb(new Float32Array(16))).toBe(-Infinity)
  })
  it('сглаживание идёт к замеру и не перескакивает', () => {
    const a = smooth(-30, -10, 200, 6000)
    expect(a).toBeGreaterThan(-30)
    expect(a).toBeLessThan(-29)
    let v = -30
    for (let i = 0; i < 300; i++) v = smooth(v, -10, 200, 6000)
    expect(v).toBeCloseTo(-10, 1)
  })
  it('новый громкий трек после тихого не стартует с чужим усилением: за 1 с — у цели', () => {
    // прошлый трек тихий (−30 дБ) → усиление +6; новый громкий (−10 дБ), замер каждые 200 мс
    let level = -30
    for (let i = 0; i < 5; i++) level = smooth(level, -10, 200, tauFor(true, -10 > level))
    expect(gainFor(level) - gainFor(-10)).toBeLessThan(1)
    // а тихий после громкого прибавляется не спеша, как раньше
    expect(tauFor(true, false)).toBeGreaterThan(tauFor(true, true))
    expect(tauFor(false, true)).toBe(tauFor(false, false))
  })
})

describe('усиление после перехода', () => {
  it('в начале нового трека убавляет быстро, прибавляет за 0,3 с', () => {
    expect(gainTauSec(true, true, false)).toBe(0.1)
    expect(gainTauSec(true, false, false)).toBe(0.3)
  })

  it('после сведения или кроссфейда не даёт резкого спада: обе стороны плавно', () => {
    expect(gainTauSec(true, true, true)).toBe(AFTER_HOLD_TAU_SEC)
    expect(gainTauSec(true, false, true)).toBe(AFTER_HOLD_TAU_SEC)
    expect(AFTER_HOLD_TAU_SEC).toBeGreaterThanOrEqual(0.8)
  })

  it('вне быстрого окна — медленно', () => {
    expect(gainTauSec(false, true, true)).toBe(1.2)
    expect(gainTauSec(false, false, false)).toBe(1.2)
  })
})
