import { describe, expect, it } from 'vitest'
import cases from '../../../../shared/studio/set-repeats.json'
import { trackEnergy } from './party-core'
import { gapOrder } from './set-builder-slots'
import { bpmDiffPct, buildSet, camelotDistance, curveTarget, type SetCurve, type SetInput } from './set-builder'

/** Одинаковые данные с телефонами. Ранжируем номера, сравниваем настоящие источники. */
const slots = (input: SetInput[]) => input.map((t, i) => ({ ...t, ref: String(i), sourceRef: t.ref }))
const adjacent = (refs: string[]) => refs.filter((ref, i) => i > 0 && ref === refs[i - 1]).length

describe('G04 · разные вхождения одного трека', () => {
  for (const sample of cases) it(sample.name, () => {
    const input = slots(sample.input)
    const ids = input.map(t => t.ref)
    const result = gapOrder(input, ids, new Set(sample.pins.map(String)), sample.curve as SetCurve, false)
    expect(result.map(Number)).toEqual(sample.expected)
    expect(result.slice().sort()).toEqual(ids.slice().sort())
    for (const i of sample.pins) expect(result[i]).toBe(String(i))
    if (!sample.pins.length) {
      const before = buildSet(sample.input.map((t, i) => ({ ...t, ref: String(i) })), sample.curve as SetCurve)
      const count = (order: string[]) => adjacent(order.map(i => input[Number(i)].sourceRef))
      expect(count(result)).toBeLessThanOrEqual(count(before.rows.map(row => row.ref)))
      expect(result[0]).toBe(before.rows[0].ref)
    }
  })

  it('сравнивает соседство, скачки, стоимость стыков и время расчёта на 100 сетах', () => {
    const blank = () => ({ adjacent: 0, jumps: 0, worst: 0, sum: 0, ms: 0 })
    const report = { greedy: blank(), twoStep: blank(), before: blank(), chain: blank() }
    for (let seed = 1; seed <= 25; seed++) {
      let state = seed
      const next = (n: number) => { state = (Math.imul(state, 1664525) + 1013904223) >>> 0; return state % n }
      const tracks = Array.from({ length: 20 }, (_, i) => ({
        ref: 'sc:' + i, bpm: 80 + next(66), key: next(24), loudness: -18 + next(13),
      }))
      const refs = [...tracks, tracks[0], tracks[6], tracks[9], tracks[15]]
      const input = slots(refs)
      const oldInput = refs.map((r, i) => ({ ...r, ref: String(i) }))
      const levels = refs.map(t => trackEnergy(t))
      const lo = Math.min(...levels), hi = Math.max(...levels), mean = levels.reduce((a,b) => a+b) / refs.length
      for (const curve of (['flat', 'rise', 'wave', 'fall'] as const)) {
        const measure = (name: keyof typeof report) => {
          const start = performance.now()
          const result = name === 'before' ? buildSet(oldInput, curve) : buildSet(input, curve, name)
          const elapsed = performance.now() - start
          const ids = result.rows.map(row => Number(row.ref))
          expect(new Set(ids).size).toBe(24)
          const costs = ids.slice(1).map((id, k) => {
            const a = refs[ids[k]], b = refs[id]
            const target = curveTarget(curve, k + 1, ids.length, lo, hi, mean)
            return camelotDistance(a.key, b.key)! + .25 * bpmDiffPct(a.bpm, b.bpm) + 10 * Math.abs(levels[id] - target)
          })
          const value = {
            adjacent: adjacent(ids.map(i => refs[i].ref)), jumps: result.jumps, worst: Math.max(...costs),
            sum: costs.reduce((a, b) => a + b), ms: elapsed,
          }
          const total = report[name]
          for (const key of Object.keys(value) as (keyof typeof value)[]) total[key] += value[key]
          return value
        }
        const greedy = measure('greedy'), twoStep = measure('twoStep')
        const before = measure('before'), after = measure('chain')
        expect(after.adjacent).toBeLessThanOrEqual(before.adjacent)
        expect(after.jumps).toBeLessThanOrEqual(before.jumps)
        expect(after.worst).toBeLessThanOrEqual(before.worst + 1e-9)
        expect(after.sum).toBeLessThanOrEqual(Math.max(before.sum, Math.min(greedy.sum, twoStep.sum)) + 1e-9)
      }
    }
    expect(report.chain.adjacent).toBeLessThan(report.before.adjacent)
    expect(report.chain.adjacent).toBeLessThan(report.greedy.adjacent)
    console.table(report)
  })
})
