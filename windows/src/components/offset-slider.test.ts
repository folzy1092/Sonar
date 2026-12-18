import { describe, expect, it } from 'vitest'
import { clampMs, fromRatio, LYRICS_OFFSET as R, nudge, offsetKey, ratioOf, signedMs } from './offset-slider'

describe('смещение текста: шаги и границы', () => {
  it('стрелки — 10 мс, с Shift и PageUp/PageDown — 100 мс', () => {
    expect(offsetKey('ArrowRight', false, 250, R)).toBe(260)
    expect(offsetKey('ArrowUp', false, 250, R)).toBe(260)
    expect(offsetKey('ArrowLeft', false, 250, R)).toBe(240)
    expect(offsetKey('ArrowDown', true, 250, R)).toBe(150)
    expect(offsetKey('PageUp', false, 250, R)).toBe(350)
    expect(offsetKey('PageDown', false, 0, R)).toBe(-100)
  })
  it('Home / End — к краям, чужие клавиши не трогаем', () => {
    expect(offsetKey('Home', false, 250, R)).toBe(-2000)
    expect(offsetKey('End', false, 250, R)).toBe(2000)
    expect(offsetKey('Enter', false, 250, R)).toBeNull()
  })
  it('шаг не выходит за ±2000 мс', () => {
    expect(nudge(1995, 10, R)).toBe(2000)
    expect(offsetKey('ArrowLeft', true, -1950, R)).toBe(-2000)
    expect(clampMs(-5000, R)).toBe(-2000)
  })
  it('точность сохраняется: шаг от 37 мс даёт 47, а не 40', () => {
    expect(nudge(37, 10, R)).toBe(47)
    expect(nudge(-37, -10, R)).toBe(-47)
  })
  it('нет «−0», дробные мс округляются', () => {
    expect(Object.is(clampMs(-0.2, R), 0)).toBe(true)
    expect(clampMs(12.6, R)).toBe(13)
  })
})

describe('смещение текста: дорожка', () => {
  it('ноль — середина дорожки, края — границы', () => {
    expect(ratioOf(0, R)).toBe(0.5)
    expect(ratioOf(-2000, R)).toBe(0)
    expect(ratioOf(4000, R)).toBe(1)
  })
  it('перетаскивание идёт по сетке 10 мс и не выходит за края', () => {
    expect(fromRatio(0.75, R)).toBe(1000)
    expect(fromRatio(0.50 + 0.0614 / 4, R)).toBe(60)
    expect(fromRatio(-1, R)).toBe(-2000)
    expect(fromRatio(2, R)).toBe(2000)
  })
  it('рядом с нулём притягивает к нулю', () => {
    expect(fromRatio(0.5 + 25 / 4000, R)).toBe(0)
    expect(fromRatio(0.5 - 30 / 4000, R)).toBe(0)
    expect(fromRatio(0.5 + 40 / 4000, R)).toBe(40)
  })
  it('подпись: знак и типографский минус', () => {
    const unit = (n: string) => `${n} мс`
    expect(signedMs(0, unit)).toBe('0 мс')
    expect(signedMs(250, unit)).toBe('+250 мс')
    expect(signedMs(-1200, unit, 'en')).toBe('−1,200 мс')
  })
})
