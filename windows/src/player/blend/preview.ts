// Только локальные записи. Две версии рендерятся без HTMLMediaElement, истории и MediaSession.
import { curvesFor, DECK_PARAMS, keyBars, tempoAt } from './curves'
import { deckValue, paramOf } from './automation'
import { lowMix } from './low-mix'
import { DeckChain } from './deck-chain'
import type { TransitionPlan } from './planner'

export const RATE = 24000
const BEFORE = 12
const AFTER = 15

/** Стенд может подставить кривые предыдущей версии, сохраняя единый тракт. */
interface PreviewFormat {
  before: number
  after: number
  curves: typeof curvesFor
}
const standard: PreviewFormat = { before: BEFORE, after: AFTER, curves: curvesFor }


export interface PreviewChoice {
  plan: TransitionPlan
  bpmA: number
  bpmB: number
  /** Только в отдельной пробе. Не попадает в настройки, рецепт или очередь. */
  balanceBass?: boolean
}

/** Нулевая точка обеих версий — начало автоматизации. Вход B может быть существенно позже. */
export function previewClock({ plan, bpmA, bpmB }: PreviewChoice, end: number, keys: number[], before = BEFORE) {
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

export function renderPreview(choice: PreviewChoice, a: AudioBuffer, b: AudioBuffer, format = standard): Promise<AudioBuffer> {
  return render(choice, a, b, false, format)
}

/** Обе версии из одного прохода. У двух независимых контекстов даже сухие
 * участки могут различаться из-за округления при автоматизации фильтров. */
export async function renderBassPair(choice: PreviewChoice, a: AudioBuffer, b: AudioBuffer): Promise<[AudioBuffer, AudioBuffer]> {
  const buffer = await render(choice, a, b, true)
  const version = (from: number) => {
    const out = new AudioBuffer({numberOfChannels:2, length:buffer.length, sampleRate:RATE})
    for (let ch=0; ch<2; ch++) out.copyToChannel(buffer.getChannelData(from + ch), ch)
    return out
  }
  return [version(0), version(2)]
}

async function render(choice: PreviewChoice, a: AudioBuffer, b: AudioBuffer, compare: boolean, format = standard) {
  const { before, after } = format
  if (!(before > 0 && after > 0 && before + after <= 90)) throw new Error('Недопустимые границы пробы')
  const { plan } = choice
  const curves = format.curves(plan, RATE / 2)
  const points = previewClock(choice, curves.endBar, keyBars(curves, 0, curves.endBar), before)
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
  const ctx = new OfflineAudioContext(compare ? 4 : 2, Math.ceil(length * RATE), RATE)
  const mix = compare ? await lowMix(ctx) : null
  let dry: AudioNode = ctx.destination
  let broken = false
  if (mix) {
    mix.onprocessorerror = () => { broken = true }
    // Обычная сумма и коррекция получают одинаковое раскрытие моно в стерео.
    dry = new GainNode(ctx, {channelCount: 2, channelCountMode: 'explicit'})
    const bus = ctx.createChannelMerger(4)
    const send = (source: AudioNode, offset: number) => {
      const stereo = ctx.createChannelSplitter(2)
      source.connect(stereo)
      stereo.connect(bus, 0, offset)
      stereo.connect(bus, 1, offset + 1)
    }
    send(dry, 0)
    send(mix, 2)
    bus.connect(ctx.destination)
  }
  const trim = 10 ** (plan.gainDb / 20)
  for (const side of ['a', 'b'] as const) {
    const source = ctx.createBufferSource()
    const chain = new DeckChain(ctx)
    source.buffer = side === 'a' ? a : b
    source.connect(chain.gain)
    if (mix) chain.output.connect(mix, 0, side === 'a' ? 0 : 1)
    chain.output.connect(dry)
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
  if (broken) throw new Error('Не удалось сравнить бас')
  return rendered
}

// Выравниваем версии по среднеквадратичному уровню без усиления и с запасом до пика.
export function matchLevels(versions: AudioBuffer[]) {
  const levels = versions.map(buffer => {
    let sum = 0, peak = 0
    for (let ch = 0; ch < buffer.numberOfChannels; ch++) {
      const samples = buffer.getChannelData(ch)
      for (let i = 0; i < samples.length; i++) {
        sum += samples[i] ** 2
        peak = Math.max(peak, Math.abs(samples[i]))
      }
    }
    const rms = Math.sqrt(sum / (buffer.length * buffer.numberOfChannels))
    if (!(rms > 1e-6 && Number.isFinite(rms))) throw new Error('Нет сигнала')
    return { peak, rms }
  })
  const target = Math.min(...levels.map(({ peak, rms }) => rms * Math.min(1, 0.9 / peak)))
  return levels.map(({ rms }) => target / rms)
}

/** Единственный владелец звука и часов. При сравнении меняется только слышимая версия. */
export class PreviewOutput {
  private current?: { src: AudioBufferSourceNode; gain: GainNode; begin: number; end: number; level: number }
  private tail?: { until: number; release: () => void }
  private zero?: number
  private gains: number[]
  constructor(private destination: AudioNode, private versions: AudioBuffer[], private ended: () => void) {
    this.gains = matchLevels(versions)
  }

  switchTo(index: number, volume: number) {
    const ctx = this.destination.context
    const now = ctx.currentTime
    const old = this.current
    this.current = undefined
    let start = now
    if (old && old.begin > now) {
      // Быстрый повтор до старта следующей версии. Предыдущая ещё уходит в ноль.
      start = old.begin
      old.src.stop()
      old.src.disconnect()
      old.gain.disconnect()
    } else if (old) {
      this.tail?.release()
      const live = Math.max(0, Math.min(1, (now - old.begin) / 0.008, (old.end - now) / 0.02))
      start = now + 0.008
      old.gain.gain.cancelScheduledValues(now)
      old.gain.gain.setValueAtTime(old.level * live, now)
      old.gain.gain.linearRampToValueAtTime(0, start)
      old.src.stop(start)
      const tail = { until: start, release: () => { old.src.disconnect(); old.gain.disconnect() } }
      this.tail = tail
      old.src.onended = () => { tail.release(); if (this.tail === tail) this.tail = undefined }
    }
    const buffer = this.versions[index]
    let offset = this.zero == null ? 0 : start - this.zero
    if (offset >= buffer.duration - 0.05) offset = 0
    this.zero = start - offset
    const src = ctx.createBufferSource()
    const gain = ctx.createGain()
    src.buffer = buffer
    src.connect(gain).connect(this.destination)
    const level = this.gains[index] * Math.min(1, Math.max(0, volume))
    const end = start + buffer.duration - offset
    gain.gain.setValueAtTime(0, start)
    gain.gain.linearRampToValueAtTime(level, start + 0.008)
    gain.gain.setValueAtTime(level, end - 0.02)
    gain.gain.linearRampToValueAtTime(0, end)
    this.current = { src, gain, begin: start, end, level }
    src.onended = () => {
      src.disconnect()
      gain.disconnect()
      if (this.current?.src === src) { this.current = undefined; this.zero = undefined; this.ended() }
    }
    try {
      src.start(start, offset)
    } catch (e) {
      this.current = undefined
      src.disconnect()
      gain.disconnect()
      this.stop()
      throw e
    }
  }

  stop() {
    const old = this.current
    this.current = undefined
    this.zero = undefined
    this.tail?.release()
    this.tail = undefined
    if (old) {
      old.src.stop()
      old.src.disconnect()
      old.gain.disconnect()
    }
  }
}
