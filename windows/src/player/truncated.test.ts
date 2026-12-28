import { describe, expect, it } from 'vitest'
import { isCutShort, isShortStream, playbackDuration } from './truncated'

describe('isCutShort', () => {
  it('отрывок 30 с у трека на 4 минуты — обрезан', () => {
    expect(isCutShort(240_000, 30_000)).toBe(true)
  })

  it('граница 60%: ровно 60% — не обрезан, чуть меньше — обрезан', () => {
    expect(isCutShort(100_000, 60_000)).toBe(false)
    expect(isCutShort(100_000, 59_999)).toBe(true)
  })

  it('доиграл до конца — не обрезан', () => {
    expect(isCutShort(200_000, 200_000)).toBe(false)
    expect(isCutShort(200_000, 195_000)).toBe(false)
  })

  it('граница ожидаемой длины: 60 с — проверяем, 59,999 с — никогда', () => {
    expect(isCutShort(60_000, 10_000)).toBe(true)
    expect(isCutShort(59_999, 10_000)).toBe(false)
  })

  it('короткие треки (меньше минуты) никогда не обрезаны', () => {
    expect(isCutShort(45_000, 5_000)).toBe(false)
    expect(isCutShort(10_000, 1_000)).toBe(false)
  })

  it('ноль, NaN, Infinity и отрицательные значения — false', () => {
    expect(isCutShort(0, 0)).toBe(false)
    expect(isCutShort(240_000, 0)).toBe(false)
    expect(isCutShort(0, 30_000)).toBe(false)
    expect(isCutShort(NaN, 30_000)).toBe(false)
    expect(isCutShort(240_000, NaN)).toBe(false)
    expect(isCutShort(Infinity, 30_000)).toBe(false)
    expect(isCutShort(240_000, Infinity)).toBe(false)
    expect(isCutShort(-240_000, 30_000)).toBe(false)
    expect(isCutShort(240_000, -1)).toBe(false)
  })
})

describe('isShortStream', () => {
  it('элемент сообщает 30 с при 4 минутах в метаданных — короткий поток', () => {
    expect(isShortStream(240_000, 30_000)).toBe(true)
  })

  it('те же границы, что у isCutShort', () => {
    expect(isShortStream(100_000, 60_000)).toBe(false)
    expect(isShortStream(100_000, 59_999)).toBe(true)
    expect(isShortStream(59_999, 1_000)).toBe(false)
  })

  it('длительность неизвестна (NaN, Infinity, 0) — не короткий', () => {
    expect(isShortStream(240_000, NaN)).toBe(false)
    expect(isShortStream(240_000, Infinity)).toBe(false)
    expect(isShortStream(240_000, 0)).toBe(false)
  })
})

it('уточняет оценку WebKit по индексу только после метаданных локального файла', () => {
  expect(playbackDuration(36520, 24000)).toBe(24000)
  expect(playbackDuration(26306, 25000)).toBe(25000)
  expect(playbackDuration(21084, 21000)).toBe(21084)
  expect(playbackDuration(30000)).toBe(30000)
  expect(playbackDuration(12000, 0)).toBe(12000)
  expect(playbackDuration(NaN, 24000)).toBe(0)
  expect(playbackDuration(Infinity, 24000)).toBe(0)
})
