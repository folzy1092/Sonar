import { expect, it } from 'vitest'
import { energyAt, energyTargets, energySeed, type SetEnergy } from './set-builder-energy'
import { gapOrder } from './set-builder-slots'
import common from './set-builder-energy.fixture.json'
import { trackEnergy } from './party-core'

it.each(common.cases)('G02 · общая цель $name', ({ points, count, offset, lo, hi, expected }) => {
  expected.forEach((value, i) => expect(energyAt(points as SetEnergy, offset + i, count, lo, hi)).toBeCloseTo(value, 9))
})

const input = (levels: number[]) => levels.map((level, i) => ({
  ref: String(i), bpm: 120, key: 0, loudness: -18 + 12 * level / 100,
}))
it('сохраняет общую шкалу и номер места в промежутке после двух закреплений', () => {
  const tracks = input([0, 100, 50, 75, 25])
  const targets = energyTargets(tracks, energySeed('wave'), 5)!
  expect(targets(2)).toBeCloseTo(trackEnergy({ bpm: 120, loudness: -6 }), 9)
  expect(gapOrder(tracks, tracks.map(t => t.ref), new Set(['0','1']), 'rise', false, targets))
    .toEqual(['0','1','3','2','4'])
})

it('достигает пика среди семи из восемнадцати и опускается к завершению', () => {
  const levels = [65,10,80,35,50,25,90,0,60,15,95,40,55,20,100,5,70,30]
  const tracks = input(levels)
  const targets = energyTargets(tracks, [0, 100, 0], 7)
  const order = gapOrder(tracks, tracks.map(t => t.ref), new Set(), 'rise', false, targets)
  const actual = order.slice(0,7).map(i => levels[Number(i)])
  expect(actual[0]).toBe(0)
  expect(actual[3]).toBeGreaterThanOrEqual(90)
  expect(actual[6]).toBeLessThanOrEqual(15)
  expect(new Set(order).size).toBe(18)
})

it('при отсутствии карты нет выдуманной шкалы', () => {
  expect(energyTargets([{ ref: '0', bpm: null, loudness: null, key: null }], [10, 85, 20], 1)).toBeUndefined()
  expect(energySeed('rise')).toEqual([0,50,100])
  expect(energySeed('fall')).toEqual([100,50,0])
  expect(energySeed('flat')).toEqual([50,50,50])
})
