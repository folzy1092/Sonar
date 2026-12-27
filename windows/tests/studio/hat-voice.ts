import { DeckChain } from '../../src/player/blend/deck-chain'
import { rampDeck, scheduleDeck } from '../../src/player/blend/automation'
import { curvesFor, restValues } from '../../src/player/blend/curves'
import { protectVoice, type TransitionPlan, type PlanOpts } from '../../src/player/blend/planner'
import type { BlendAnalysis } from '../../src/player/blend/analysis'

export async function measure(rate: number) {
  const track = {
    durationMs: 10000, firstBeatMs: 0, downbeat: 0, beatMs: 500,
    bars: { highAttack: [.8,.8,.8,.8], energy: [.8,.8,.8,.8], onsets: [.7,.7,.7,.7] }
  } as BlendAnalysis
  const opts = { vocalsA: {confidence: .9, spans: [{role:'main',startMs:2000,endMs:6000}]} } as PlanOpts
  const raw = {
    kind: 'smooth', bars: 4, sync: false, outMs: 0, endAMs: 8000, inMs: 0, inAtBar: 0,
    tempoA: 120, tempoB: 120, gainDb: 0, ambientTrim: Array(9).fill(1)
  } as TransitionPlan
  const plan = protectVoice(raw,track,track,opts)
  if (!plan.highTrimB || plan.highTrimA) throw new Error('voice')
  const render = async (transition: TransitionPlan) => {
    const ctx = new OfflineAudioContext(2, rate*9, rate)
    const deck = new DeckChain(ctx)
    deck.output.connect(ctx.destination)
    const source = ctx.createBufferSource()
    source.buffer = ctx.createBuffer(2,rate*9,rate)
    // На одном канале контроль середины, на втором верхняя полоса.
    for (const [ch,hz] of [[0,440], [1,8500]]) {
      const data = source.buffer.getChannelData(ch)
      for (let i=0;i<data.length;i++) data[i] = .2 * Math.sin(2*Math.PI*i*hz/rate)
    }
    source.connect(deck.gain)
    scheduleDeck(deck,curvesFor(transition,rate/2),'b',{bar:0,t0:0,secPerBar:2,horizonSec:8})
    source.start()
    const suspended = ctx.suspend(8.1)
    const signal = ctx.startRendering()
    await suspended
    rampDeck(deck,restValues(rate/2),ctx.currentTime,.025)
    await ctx.resume()
    const output = await signal
    return [0,1].map(ch => {
      const data = output.getChannelData(ch)
      let peak = 0
      for (const v of data) peak = Math.max(peak,Math.abs(v))
      const level = (start: number) => {
        let power = 0
        for (let i=start*rate;i<(start+.25)*rate;i++) power += data[i]*data[i]
        return 10*Math.log10(power/(rate*.25))
      }
      return [level(1),level(4),level(8.5),peak]
    })
  }
  return [await render(raw), await render(plan)]
}
