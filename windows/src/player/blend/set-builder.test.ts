import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { bpmDiffPct, buildSet, camelotDistance, curveTarget, type SetInput } from './set-builder'
import { trackEnergy } from './party-core'

const fixture = JSON.parse(readFileSync(new URL('./set-builder.fixture.json', import.meta.url), 'utf8')) as {
  input: SetInput[]
  expected: Record<string, { order: string[]; jumps: number }>
  chain: Record<string, { order: string[]; jumps: number }>
}

const tr = (ref: string, bpm: number, key: number | null, loudness: number): SetInput => ({ ref, bpm, key, loudness })
const none = (ref: string): SetInput => ({ ref, bpm: null, key: null, loudness: null })
const energies = (refs: string[], input: SetInput[]) =>
  refs.map((r) => {
    const x = input.find((i) => i.ref === r)!
    return trackEnergy({ bpm: x.bpm!, loudness: x.loudness! })
  })

describe('сет-билдер: части', () => {
  it('Camelot: та же клетка и параллельная — 0, ±1 — 1, дальше по кругу, другая буква +1', () => {
    expect(camelotDistance(0, 0)).toBe(0) // 8B → 8B
    expect(camelotDistance(0, 21)).toBe(0) // 8B → 8A (ля минор)
    expect(camelotDistance(0, 7)).toBe(1) // до → соль: 8B → 9B
    expect(camelotDistance(0, 5)).toBe(1) // до → фа: 8B → 7B
    expect(camelotDistance(0, 2)).toBe(2) // до → ре: 8B → 10B
    expect(camelotDistance(0, 6)).toBe(6) // до → фа-диез: напротив
    expect(camelotDistance(0, 16)).toBe(2) // до → ми минор: 8B → 9A
    expect(camelotDistance(null, 0)).toBeNull()
  })
  it('темп: половинный и двойной — тот же, иначе процент', () => {
    expect(bpmDiffPct(128, 64)).toBe(0)
    expect(bpmDiffPct(70, 140)).toBe(0)
    expect(bpmDiffPct(100, 104)).toBeCloseTo(4)
    expect(bpmDiffPct(0, 120)).toBe(0)
  })
  it('кривые: ровно, разгон, волна, на спад', () => {
    expect(curveTarget('flat', 3, 5, 0.2, 0.8, 0.5)).toBe(0.5)
    expect(curveTarget('rise', 0, 5, 0.2, 0.8, 0.5)).toBeCloseTo(0.2)
    expect(curveTarget('rise', 4, 5, 0.2, 0.8, 0.5)).toBeCloseTo(0.8)
    expect(curveTarget('fall', 0, 5, 0.2, 0.8, 0.5)).toBeCloseTo(0.8)
    expect(curveTarget('wave', 2, 5, 0.2, 0.8, 0.5)).toBeCloseTo(0.8)
    expect(curveTarget('wave', 4, 5, 0.2, 0.8, 0.5)).toBeCloseTo(0.2)
    expect(curveTarget('rise', 0, 1, 0.2, 0.8, 0.5)).toBeCloseTo(0.2)
  })
})

describe('сет-билдер: порядок', () => {
  it('общий пример ПК и iPhone — тот же порядок', () => {
    for (const c of (['flat', 'rise', 'wave', 'fall'] as const)) {
      const previous = buildSet(fixture.input, c, 'twoStep')
      expect(previous.rows.map((x) => x.ref), c).toEqual(fixture.expected[c].order)
      expect(previous.jumps, c).toBe(fixture.expected[c].jumps)
      const r = buildSet(fixture.input, c)
      expect(r.rows.map((x) => x.ref), c).toEqual(fixture.chain[c].order)
      expect(r.jumps, c).toBe(fixture.chain[c].jumps)
      expect(r.jumps, c).toBeLessThanOrEqual(previous.jumps)
      expect(r.rows[0], c).toEqual(previous.rows[0])
    }
  })
  it('при равной стоимости сохраняет входной порядок и хвост без анализа', () => {
    const tracks = Array.from({ length: 96 }, (_, i) => tr('sc:' + i, 128, 0, -10))
    const input = [none('x'), tracks[0], ...tracks, none('y'), none('x')]
    for (const mode of ['greedy', 'twoStep', 'chain'] as const) {
      const r = buildSet(input, 'wave', mode)
      expect(r.rows.map(x => x.ref)).toEqual([...tracks.map(x => x.ref), 'x', 'y'])
      expect(r.jumps).toBe(0)
    }
  })
  it('без анализа — в конец в своём порядке, с пометкой', () => {
    const r = buildSet(fixture.input, 'flat')
    const tail = r.rows.slice(-2)
    expect(tail.map((x) => x.ref)).toEqual(['sc:4', 'ym:10'])
    expect(tail.every((x) => !x.analyzed && !x.jump)).toBe(true)
    expect(r.analyzed).toBe(10)
  })
  it('разгон: энергия в первой половине ниже, чем во второй', () => {
    const order = buildSet(fixture.input, 'rise').rows.filter((x) => x.analyzed).map((x) => x.ref)
    const e = energies(order, fixture.input)
    const half = (xs: number[]) => xs.reduce((a, b) => a + b, 0) / xs.length
    expect(half(e.slice(0, 5))).toBeLessThan(half(e.slice(5)))
  })
  it('на спад: начинается с самого энергичного', () => {
    const order = buildSet(fixture.input, 'fall').rows.map((x) => x.ref)
    const e = energies(order.slice(0, 10), fixture.input)
    expect(e[0]).toBe(Math.max(...e))
  })
  it('волна: пик ближе к середине, чем к краям', () => {
    const order = buildSet(fixture.input, 'wave').rows.filter((x) => x.analyzed).map((x) => x.ref)
    const e = energies(order, fixture.input)
    const peak = e.indexOf(Math.max(...e))
    expect(peak).toBeGreaterThan(0)
    expect(peak).toBeLessThan(e.length - 1)
  })
  it('ровно: старт ближе всех к средней энергии', () => {
    const input = [tr('a', 120, 0, -20), tr('b', 124, 0, -10), tr('c', 128, 0, -4)]
    expect(buildSet(input, 'flat').rows[0].ref).toBe('b')
  })
  it('один трек — он и есть сет, без скачков', () => {
    const r = buildSet([tr('a', 120, 0, -10)], 'rise')
    expect(r.rows).toEqual([{ ref: 'a', bpm: 120, key: 0, analyzed: true, jump: false }])
    expect(r.jumps).toBe(0)
  })
  it('все без анализа — порядок как был, анализа ноль', () => {
    const r = buildSet([none('a'), none('b'), none('c')], 'wave')
    expect(r.rows.map((x) => x.ref)).toEqual(['a', 'b', 'c'])
    expect(r.analyzed).toBe(0)
    expect(r.jumps).toBe(0)
  })
  it('одинаковый темп — решает тональность: соседи по кругу идут подряд', () => {
    const input = [tr('c', 125, 0, -10), tr('fs', 125, 6, -10), tr('g', 125, 7, -10), tr('d', 125, 2, -10)]
    const order = buildSet(input, 'flat').rows.map((x) => x.ref)
    expect(order).toEqual(['c', 'g', 'd', 'fs'])
  })
  it('повторы ref — один раз', () => {
    const r = buildSet([tr('a', 120, 0, -10), tr('a', 120, 0, -10), none('b'), none('b')], 'flat')
    expect(r.rows.map((x) => x.ref)).toEqual(['a', 'b'])
  })
  it('скачок — когда тональность далеко или темп разошёлся', () => {
    const r = buildSet([tr('a', 120, 0, -10), tr('b', 150, 0, -10)], 'flat')
    expect(r.rows[1].jump).toBe(true)
    expect(r.jumps).toBe(1)
    const smooth = buildSet([tr('a', 120, 0, -10), tr('b', 122, 7, -10)], 'flat')
    expect(smooth.jumps).toBe(0)
  })
})
