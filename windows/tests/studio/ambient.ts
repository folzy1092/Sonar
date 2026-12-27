import { DeckChain } from '../../src/player/blend/deck-chain'
import { scheduleDeck } from '../../src/player/blend/automation'
import { curvesFor } from '../../src/player/blend/curves'
import { loudnessOf } from '../../src/player/blend/loudness'
import { balanceAmbient, type TransitionPlan } from '../../src/player/blend/planner'
import type { BlendAnalysis } from '../../src/player/blend/analysis'

export async function measure(rate: number) {
  const signal = (t: number, hz: number) => (.01 + .009 * Math.sin(Math.PI*t/16)) * Math.sin(2*Math.PI*t*hz)
  const analysis = (hz: number) => {
    const localLufs: number[] = []
    loudnessOf(Float32Array.from({length:11025*16}, (_,i) => signal(i/11025,hz)), localLufs)
    return {beatMs:500,gridStable:false,localLufs} as BlendAnalysis
  }
  const raw = {kind:'smooth',sync:false,bars:8,outMs:0,endAMs:16000,inAtBar:0,inMs:0,tempoA:120,tempoB:120,gainDb:0} as TransitionPlan
  const plan = balanceAmbient(raw,analysis(440),analysis(550))
  if (!plan.ambientTrim) throw new Error('no trim')
  const render = async (adjusted: boolean) => {
    const ctx = new OfflineAudioContext(2, rate*16, rate)
    const curves = curvesFor(adjusted ? plan : {...plan,ambientTrim:plan.ambientTrim!.map(()=>1)}, rate/2)
    for (const [side,hz] of [['a',440],['b',550]] as const) {
      const deck = new DeckChain(ctx)
      deck.output.connect(ctx.destination)
      const source = ctx.createBufferSource()
      source.buffer = ctx.createBuffer(1,rate*16,rate)
      const data = source.buffer.getChannelData(0)
      for (let i=0;i<data.length;i++) data[i] = signal(i/rate,hz)
      source.connect(deck.gain)
      scheduleDeck(deck,curves,side,{bar:0,t0:0,secPerBar:2,horizonSec:16})
      source.start()
    }
    const pcm = (await ctx.startRendering()).getChannelData(0)
    const levels = []
    for (let start=0;start<pcm.length;start+=rate) {
      let power = 0
      for (let i=start;i<start+rate;i++) power += pcm[i]*pcm[i]
      levels.push(10*Math.log10(power/rate))
    }
    return {range:Math.max(...levels)-Math.min(...levels),low:Math.min(...levels)}
  }
  return [await render(false),await render(true)]
}
