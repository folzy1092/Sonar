import { describe, expect, it } from 'vitest'
import { frameFeatures, SAMPLE_RATE } from './features'
import { kickMasks, groove, guidedSwap } from './groove'
import { bassTransfer } from './arrangement'
import type { BlendAnalysis } from './analysis'

const starts = [1000,3000,5000,7000,9000,11000,13000,15000]
function signal(ms: number[], hz: number) {
  const x = new Float32Array(SAMPLE_RATE * 18)
  for (const at of ms) {
    const base = Math.round(at * SAMPLE_RATE / 1000)
    for (let i = 0; i < 0.12 * SAMPLE_RATE; i++)
      x[base+i] = .7 * Math.exp(-i / (0.035 * SAMPLE_RATE)) * Math.sin(2*Math.PI*hz*i/SAMPLE_RATE)
  }
  return frameFeatures(x)
}
const four = 0x1111
const mask = [1,0,0,0,0,0x4440,four,0]
const track = (kicks: number[]) => ({version:2, gridStable:true,
  bars:{low:kicks.map(()=>.9),onsets:kicks.map(()=>.9),kicks}}) as BlendAnalysis

describe('Устойчивая серия низких атак', () => {
  it('сохраняет положение в такте, не принимает высокую атаку и тишину', () => {
    const times = [1000,11750,12250,12750,13000,13500,14000,14500]
    expect(kickMasks(signal(times,75),starts,2000)).toEqual(mask)
    expect(kickMasks(signal(times,3800),starts,2000)).toEqual(starts.map(()=>0))
    expect(kickMasks(signal([],75),starts,2000)).toEqual(starts.map(()=>0))
  })
  it('игнорирует одиночные всплески по краям и учитывает вход внутри такта', () => {
    expect(groove([...mask,0,1],0,10)).toEqual([86,90,94,96,100,104,108])
    expect(groove(mask,6,8)).toEqual([96,100,104,108])
    expect(groove([1,0,0,0x11,0,1],0,6)).toEqual([])
  })
  it('сохраняет низ A до устойчивого входа B, включая сдвиг на три восьмых такта', () => {
    const a = track(starts.map(()=>four))
    const b = track(mask)
    expect(bassTransfer(a,b,0,0,8,1)).toBe(5.375)
    expect(bassTransfer(a,b,0,1,8,1)).toBe(4.375)
    expect(bassTransfer(a,b,0,1,4,2)).toBe(2.1875)
    expect(bassTransfer(a,b,0,4,4,.5)).toBe(2.75)
    b.gridStable = false
    expect(bassTransfer(a,b,0,0,8,1)).toBeUndefined()
  })
  it('держит A при подтверждённом отсутствии баса B, не додумывает неполную карту', () => {
    const a = track(starts.map(()=>four))
    const b = track(starts.map(()=>0))
    b.bars.low.fill(.05)
    expect(bassTransfer(a,b,0,0,8,1)).toBe(7.75)
    expect(bassTransfer(a,b,0,1,8,1)).toBeUndefined()
  })
  it('находит последний устойчивый удар A и ближайший следующий удар B', () => {
    const a = track([four,four,four,0x11,0,0,0,1])
    const b = track(starts.map(()=>four))
    expect(guidedSwap(a.bars,b.bars,0,0,8,1)).toBe(3.5)
    expect(guidedSwap(b.bars,b.bars,0,0,8,1)).toBe(4)
    expect(guidedSwap(b.bars,track([1,0,0,0,1,0,0,1]).bars,0,0,8,1)).toBeUndefined()
  })
})
