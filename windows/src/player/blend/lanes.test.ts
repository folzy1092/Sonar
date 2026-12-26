import { describe, expect, it } from 'vitest'
import { editor, lanes, type LaneChoice } from './lanes'
import type { TransitionPlan } from './planner'

function pair(): LaneChoice {
  const source = { stable: true, durationMs: 120000 }
  return {
    sourceA: { ...source }, sourceB: { ...source }, bpmA: 120, bpmB: 120,
    plan: { kind: 'bass', bars: 8, inAtBar: 0, outMs: 84000, endAMs: 100000, cutOutMs: 0,
      inMs: 0, tempoA: 120, tempoB: 120, beatRatio: 1, gainDb: 0, sync: true } as TransitionPlan,
  }
}
describe('Две шкалы предпросмотра', () => {
  it('границы основного и фонового голоса в общей точке, а не в часах файла', () => {
    const c = pair()
    c.sourceA.timing = {confidence:1,spans:[{startMs:92000,endMs:93000,role:'main'}]}
    c.sourceB.timing = {confidence:1,spans:[{startMs:8000,endMs:9000,role:'adlib'}]}
    const graph = lanes(c)!
    expect(graph.a.spans[0].left).toBeCloseTo(0.5)
    expect(graph.a.spans[0].right).toBeCloseTo(graph.b.spans[0].right)
    expect(graph.b.spans[0].role).toBe('adlib')
    expect(graph.swap).toBe(.5)
    expect(graph.bars.length).toBe(9)
    expect(graph.a.gain.at(-1)![1]).toBe(0)
    expect(graph.b.gain.at(-1)![1]).toBe(1)
  })
  it('100→71 без sync, вторая запись только с четвёртого такта', () => {
    const c = pair()
    c.bpmA = c.plan.tempoA = 100
    c.bpmB = c.plan.tempoB = 71
    Object.assign(c.plan,{sync:false,kind:'filter',bars:4,inAtBar:3})
    c.sourceB.timing = {confidence:1,spans:[{startMs:600,endMs:1400,role:'main'}]}
    const graph = lanes(c)!
    expect(graph.seconds).toBeCloseTo(9.6)
    expect(graph.b.gain[0][0]).toBeCloseTo(.75)
    expect(graph.b.spans[0].left).toBeCloseTo(7.8/9.6)
    expect(editor(c)).toBeNull()
  })
  it('при смене темпа голос попадает в положение B по реальной скорости', () => {
    const c = pair()
    c.bpmB = c.plan.tempoB = 126
    c.sourceB.timing = {confidence:1,spans:[{startMs:4*240000/126,endMs:8000,role:'main'}]}
    const graph = lanes(c)!
    expect(graph.b.spans[0].left).toBeCloseTo(graph.bars[4],6)
    expect(graph.bars[4]).toBeGreaterThan(0.5)
  })
  it('нет выдуманных тактов при нестабильной сетке или слабых таймингах', () => {
    const c = pair()
    c.sourceA.stable = false
    c.sourceB.timing = {confidence:.4,spans:[{startMs:12,endMs:333,role:'main'}]}
    const graph = lanes(c)!
    expect(graph.bars).toEqual([])
    expect(graph.a.spans).toEqual([])
    expect(graph.b.timed).toBe(false)
    expect(editor(c)).toBeNull()
    c.plan.bassSwapBar = NaN
    expect(lanes(c)).toBeNull()
  })
  it('сдвиг границ с шагом доли и без привязки не меняет исходный план', () => {
    const c = pair(), before = structuredClone(c)
    const tools = editor(c)!
    const changed = tools.edit({ start:1, end:31, swap:16.25 })!
    expect(changed.plan.outMs).toBe(84500)
    expect(changed.plan.endAMs).toBe(99500)
    expect(changed.plan.bars).toBe(7.5)
    expect(changed.plan.bassSwapBar).toBe(3.8125)
    expect(lanes(changed)!.swap).toBeCloseTo(15.25/30)
    expect(c).toEqual(before)
    expect(tools.edit({ ...tools.original, swap:32 })).toBeNull()
    expect(tools.edit({ ...tools.original, start:NaN })).toBeNull()
    c.sourceB.durationMs = 30000
    expect(editor(c)!.edit(tools.original)).toBeNull()
  })
})
