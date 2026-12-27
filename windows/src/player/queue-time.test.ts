import { expect, it } from 'vitest'
import { queueWallMs, remainingClock } from './queue-time'

it('учитывает оба вхождения и скорость, вычитает кроссфейд по настенным часам', () => {
  expect(queueWallMs([120000, 120000, 60000], 2, 6000)).toBe(138000)
  expect(remainingClock(138000, 60000, 2)).toBe('1:48')
  expect(remainingClock(3600100, 0, 1)).toBe('1:00:01')
  expect(remainingClock(12000, 16000, 1)).toBe('0:00')
})

it('считает от входа B с задержкой, без двойного перекрытия и пропущенного вступления', () => {
  const plan = { bars: 4, inAtBar: 1, outMs: 90000, endAMs: 106000, inMs: 10000 }
  expect(queueWallMs([120000, 60000], 2, 6000, plan)).toBe(72000)
  expect(queueWallMs([120000, 60000], 2, 6000, {...plan, inMs: 65000})).toBe(84000)
})

it('не суммирует неизвестные записи как нулевые', () => {
  for (const n of [0, -1, NaN, Infinity]) {
    expect(queueWallMs([50000, n], 1, 0)).toBeNull()
    expect(queueWallMs([50000], n, 0)).toBeNull()
  }
  expect(queueWallMs([10000, 20000], 1, 6000)).toBe(30000)
})
