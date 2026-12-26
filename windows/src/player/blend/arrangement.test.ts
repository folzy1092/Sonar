import { expect, it } from 'vitest'
import { spanIndex } from './arrangement'

it('находит первую незавершённую реплику при пересечении, тишине и равных границах', () => {
  const spans = [[1,5],[4,10],[6,7],[8,9],[12,50],[15,25],[40,60],[60,61]]
    .map(([startMs,endMs]) => ({startMs,endMs,role:'main' as const}))
  const first = spanIndex(spans)
  for (let ms = 0; ms <= 65; ms += .5) {
    const i = spans.findIndex(s => s.endMs > ms)
    expect(first(ms)).toBe(i < 0 ? spans.length : i)
  }
  expect(spanIndex([])(1)).toBe(0)
})
