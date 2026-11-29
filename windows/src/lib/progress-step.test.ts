import { describe, expect, it } from 'vitest'
import { MIN_STEPS, progressStepper } from './progress-step'

describe('шаг полосы прогресса', () => {
  it('трек на 4 минуты, полоса 1280 px: пишем несколько раз в секунду, а не 60', () => {
    const step = progressStepper(() => 1280, () => 1)
    let writes = 0
    // минута игры по 60 кадров в секунду
    for (let f = 0; f < 60 * 60; f++) if (step(f / 60 / 240) !== null) writes++
    expect(writes).toBeGreaterThan(60 * 5)
    expect(writes).toBeLessThan(60 * 12)
  })

  it('та же позиция — не пишем; перемотка — сразу', () => {
    const step = progressStepper(() => 400, () => 1)
    expect(step(0.5)).toBe(0.5)
    expect(step(0.5)).toBeNull()
    expect(step(0.50001)).toBeNull()
    expect(step(0.9)).toBeCloseTo(0.9, 3)
    expect(step(0)).toBe(0)
  })

  it('ширина ещё не измерена или узкая — не меньше MIN_STEPS шагов', () => {
    const step = progressStepper(() => 0, () => 1)
    step(0)
    let writes = 0
    for (let i = 1; i <= 1000; i++) if (step(i / 1000) !== null) writes++
    expect(writes).toBe(MIN_STEPS)
  })

  it('ширина поменялась — пишем заново; мусор на входе — 0…1', () => {
    let w = 400
    const step = progressStepper(() => w, () => 2)
    expect(step(0.25)).toBe(0.25)
    w = 800
    expect(step(0.25)).toBe(0.25)
    expect(step(Number.NaN)).toBe(0)
    expect(step(7)).toBe(1)
    expect(step(-1)).toBe(0)
  })
})
