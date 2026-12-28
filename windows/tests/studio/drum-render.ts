// Рендер импульсов для измерения перекрытия ударных в тесте D03.
import { curvesFor, DECK_PARAMS, keyBars, tempoAt } from '../../src/player/blend/curves'
import { deckValue, paramOf } from '../../src/player/blend/automation'
import { DeckChain } from '../../src/player/blend/deck-chain'
import type { TransitionPlan } from '../../src/player/blend/planner'

export const RATE = 24000
const BEFORE = 12
const AFTER = 15

export interface DrumPlan {
  plan: TransitionPlan
  bpmA: number
  bpmB: number
}

export function drumClock({ plan, bpmA, bpmB }: DrumPlan, end: number, keys: number[], before = BEFORE) {
  const points = new Set([0, plan.inAtBar, end, ...keys])
  for (let bar = 1 / 64; bar < end; bar += 1 / 64) points.add(bar)
  let time = before
  let prev = 0
  return [...points].sort((a, b) => a - b).map(bar => {
    const bpm = tempoAt(plan, bar) ?? plan.tempoA
    // На линейной рампе скорости интеграл равен среднему концевых значений × время.
    time += (bar - prev) * 480 / (bpm + (tempoAt(plan, prev) ?? plan.tempoA))
    prev = bar
    return { bar, time, a: bpm / bpmA, b: (plan.sync ? bpm * plan.beatRatio : plan.tempoB) / bpmB }
  })
}

export async function renderDrums(choice: DrumPlan, a: AudioBuffer, b: AudioBuffer) {
  const before = BEFORE, after = AFTER
  const { plan } = choice
  const curves = curvesFor(plan, RATE / 2)
  const points = drumClock(choice, curves.endBar, keyBars(curves, 0, curves.endBar), before)
  const length = points.at(-1)!.time + after
  const offset = plan.outMs / 1000 - before * points[0].a
  const cue = points.find(p => p.bar === plan.inAtBar)!
  if (!(offset >= 0 && length <= 150 && plan.endAMs / 1000 <= a.duration && plan.inMs >= 0))
    throw new Error('Недостаточно записи A')
  let needB = plan.inMs / 1000 + after * points.at(-1)!.b
  for (let i = 1; i < points.length; i++) {
    const x = points[i - 1], y = points[i]
    if (x.bar >= plan.inAtBar) needB += (y.time - x.time) * (x.b + y.b) / 2
  }
  if (needB > b.duration) throw new Error('Недостаточно записи B')
  const ctx = new OfflineAudioContext(2, Math.ceil(length * RATE), RATE)
  const trim = 10 ** (plan.gainDb / 20)
  for (const side of ['a', 'b'] as const) {
    const source = ctx.createBufferSource()
    const chain = new DeckChain(ctx)
    source.buffer = side === 'a' ? a : b
    source.connect(chain.gain)
    chain.output.connect(ctx.destination)
    chain.delay.delayTime.value = curves.echoDelaySec
    source.playbackRate.setValueAtTime(points[0][side], 0)
    for (const p of points) source.playbackRate.linearRampToValueAtTime(p[side], p.time)
    for (const field of DECK_PARAMS) {
      if (!curves[side][field]?.length && field !== 'gain') continue
      const param = paramOf(chain, field)
      param.setValueAtTime(deckValue(curves, side, field, 0, trim), before)
      for (const p of points) if (p.bar > 0)
        param.linearRampToValueAtTime(deckValue(curves, side, field, p.bar, trim), p.time)
    }
    if (side === 'a') {
      source.start(0, offset)
      source.stop(length - after)
    } else source.start(cue.time, plan.inMs / 1000)
  }
  const rendered = await ctx.startRendering()
  return rendered
}

