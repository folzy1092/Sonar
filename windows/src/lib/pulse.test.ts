import { describe, expect, it } from 'vitest'
import { PRESS_WINDOW_MS, shouldPulse } from './pulse'

describe('shouldPulse', () => {
  it('играет только после нажатия на кнопку', () => {
    expect(shouldPulse(false, true, 1000, 1200)).toBe(true)
    expect(shouldPulse(false, true, -Infinity, 1200)).toBe(false)              // сменился трек — уже в Любимых
    expect(shouldPulse(false, true, 1000, 1000 + PRESS_WINDOW_MS)).toBe(false) // нажимали давно
    expect(shouldPulse(true, true, 1000, 1200)).toBe(false)
    expect(shouldPulse(true, false, 1000, 1200)).toBe(false)
  })
})
