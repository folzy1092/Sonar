import { expect, it } from 'vitest'
import fixture from './sections.fixture.json'
import { sectionsOf } from './sections'
import type { Bars, Phrase } from './structure'

function describeBlocks(blocks: (number | string)[][]) {
  const bars: Bars = { energy: [], low: [], mid: [], onsets: [] }
  const chroma: Float32Array[] = []
  const phrases: Phrase[] = []
  for (const [first, last, density, group] of blocks) {
    phrases.push({ bar: bars.energy.length, kind: 'body' })
    for (let i = 0; i < 8; i++) {
      const x = Number(first) + (Number(last) - Number(first)) * i / 7
      bars.energy.push(x)
      bars.low.push(.88 * x)
      bars.mid.push(.7 * x)
      bars.onsets.push(Number(density))
      const v = new Float32Array(12)
      v[Number(group) * 3 + i % 2] = 1
      chroma.push(v)
    }
  }
  return sectionsOf(bars, chroma, phrases)
}

it('различает шесть ролей по границам, динамике и повторам', () => {
  const result = describeBlocks(fixture.blocks)
  expect(result.map(x => x.role)).toEqual(fixture.blocks.map(b => b[4]))
  expect(result.every((x, i) => x.confidence >= .7 && x.confidence <= 1 && x.bar === i * 8)).toBe(true)
})

it('не называет закономерностью один громкий отрезок или ровную петлю', () => {
  for (const blocks of [Array(10).fill([.6,.6,.7,1]), [[.6,.6,.5,1],[1,1,.9,2],[.63,.63,.52,3]]]) {
    const result = describeBlocks(blocks)
    expect(result.every(x => x.role === 'unknown' && x.confidence === 0)).toBe(true)
  }
})

it('похожая огибающая с другим содержанием не подтверждает припев', () => {
  const blocks = fixture.blocks.map(x => [...x])
  blocks[6][3] = 3
  expect(describeBlocks(blocks).map(x => x.role)).not.toContain('chorus')
})
