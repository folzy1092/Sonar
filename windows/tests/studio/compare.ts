// Автономный стенд. Сигнал создаётся в браузере, сеть, файлы и плеер не используются.
import { plan } from '../../src/player/blend/planner'
import { previewClock, PreviewOutput, RATE, renderPreview, matchLevels } from '../../src/player/blend/preview'
import { curvesFor, keyBars } from '../../src/player/blend/curves'
import type { BlendAnalysis } from '../../src/player/blend/analysis'

function track(ref: string, bpm: number, late: boolean): BlendAnalysis {
  const fill = (v: number) => Array(64).fill(v)
  const endMs = 64 * 240000 / bpm
  return {
    version: 1, ref, bpm, beatMs: 60000 / bpm, durationMs: endMs + 2000, endMs, startMs: 0,
    bpmConf: 0.9, firstBeatMs: 0, downbeat: 0, gridStable: true, key: 0, keyConf: 0.8, loudness: -10,
    bars: { energy: fill(0.85), low: fill(0.85).fill(0.04, 0, late ? 8 : 0), mid: fill(0.3), onsets: fill(0.85) },
    phrases: [{ bar: 0, kind: 'intro' }, { bar: 16, kind: 'body' }, { bar: 32, kind: 'drop' }, { bar: 48, kind: 'outro' }],
  }
}

function pulses(track: BlendAnalysis, right: boolean) {
  const buffer = new AudioBuffer({ length: Math.ceil(track.durationMs * RATE / 1000), numberOfChannels: 2, sampleRate: RATE })
  const samples = buffer.getChannelData(right ? 1 : 0)
  for (let i = 0; i < samples.length; i++) {
    const phase = i / RATE * track.bpm / 60
    const dt = (phase % 1) * 60 / track.bpm
    const low = track.bars.low[Math.floor(phase / 4)] ?? 0
    samples[i] = 0.048 * Math.sin(2 * Math.PI * (right ? 310 : 205) * i / RATE)
      + 0.24 * Math.sin(2 * Math.PI * (right ? 950 : 750) * dt) * Math.exp(-dt * 155)
      + 0.38 * low * Math.sin(2 * Math.PI * (right ? 73 : 58) * dt) * Math.exp(-dt * 11)
  }
  return buffer
}

async function test(late: boolean) {
  const a = track('a', late ? 128 : 100, false), b = track('b', late ? 126 : 71, late)
  const options = { type: 'auto' as const, timing: { mode: 'auto' as const }, lengthSec: late ? 22 : 10,
    cutSec: late ? 0 : 8, tempoTolPct: 6, keyShift: true, rateA: 1, rateB: 1, linkedA: false, linkedB: false }
  const plans = plan(a, b, options)
  const chosen = plans.find(p => p.kind === (late ? 'bass' : 'filter'))!
  if (late ? chosen.bassSwapBar !== 8 : chosen.inAtBar !== chosen.bars - 1) throw new Error('Изменился выбор планировщика')
  const baseline = { ...chosen, inAtBar: 0, bassSwapBar: undefined }
  const left = pulses(a, false), right = pulses(b, true)
  const versions = []
  const metrics = []
  for (const p of [baseline, chosen]) {
    const choice = { plan: p, bpmA: a.bpm, bpmB: b.bpm }
    const c = curvesFor(p, RATE / 2)
    const points = previewClock(choice, c.endBar, keyBars(c, 0, c.endBar))
    const rendered = await renderPreview(choice, left, right)
    const leftOut = rendered.getChannelData(0), rightOut = rendered.getChannelData(1)
    const onset = rightOut.findIndex(v => Math.abs(v) > 1e-5) / RATE
    const pulse = rightOut.findIndex(v => Math.abs(v) > 0.001) / RATE
    const cue = points.find(x => x.bar === p.inAtBar)!.time
    const last = points.at(-1)!.time
    if (onset < cue - 0.001 || onset > cue + 0.1 || pulse < onset || pulse > cue + 60 / a.bpm + 0.01 || Math.abs(rendered.duration - last - 15) > 0.001 ||
      !leftOut.slice(RATE, 2 * RATE).some(v => Math.abs(v) > 0.01) || leftOut.slice(-RATE).some(v => Math.abs(v) > 0.001) ||
      !rightOut.slice(-RATE).some(v => Math.abs(v) > 0.01)) throw new Error('Нарушена граница сигнала ' + JSON.stringify({onset, cue, last, duration:rendered.duration, late, left: leftOut[RATE + 60], lastLeft: leftOut.at(-1000), lastRight: rightOut.at(-1000)}))
    metrics.push({ onset, pulse, cue, last, seconds: rendered.duration, swap: p.bassSwapBar ?? p.bars / 2 })
    versions.push(rendered)
  }
  const gains = matchLevels(versions)
  const rms = versions.map((v, i) => {
    let total = 0
    for (let ch = 0; ch < 2; ch++) for (const x of v.getChannelData(ch)) total += (gains[i] * x) ** 2
    return Math.sqrt(total / (v.length * 2))
  })
  if (Math.abs(rms[0] - rms[1]) > 1e-6) throw new Error('Уровни не совпадают')
  return { metrics, rms, versions }
}

const byId = (id: string) => document.getElementById(id)!
const status = byId('status')
const buttons = [...document.querySelectorAll('button[data-version]')]
let ctx: AudioContext | undefined
let output: PreviewOutput | undefined
let active = -1, pair = 0
let results: Awaited<ReturnType<typeof test>>[] = []
function stop() {
  output?.stop()
  output = undefined
  active = -1
  buttons.forEach(b => b.setAttribute('aria-pressed', 'false'))
  byId('stop').setAttribute('disabled', '')
}
function describe() {
  const { metrics: [x, y] } = results[pair]
  status.textContent = pair === 0 ? 'Справа слышно вступление. В первом варианте оно начинается на ' + x.cue.toFixed(1) +
    ' с, во втором на ' + y.cue.toFixed(1) + ' с.' : 'Слушай низ перед девятым тактом. В первом варианте смена на такте ' +
    (x.swap + 1) + ', во втором на такте ' + (y.swap + 1) + '.'
}
const init = async () => {
  for (const late of [false, true]) results.push(await test(late))
  byId('pair').removeAttribute('disabled')
  describe()
  byId('pair').onchange = e => { stop(); pair = +(e.target as HTMLSelectElement).value; describe() }
  byId('stop').onclick = stop
  window.addEventListener('pagehide', stop)
  buttons.forEach((b, i) => {
    b.removeAttribute('disabled')
    b.onclick = async () => {
      if (active === i) return stop()
      ctx ??= new AudioContext()
      active = i
      buttons.forEach((button, j) => button.setAttribute('aria-pressed', String(i === j)))
      byId('stop').removeAttribute('disabled')
      await ctx.resume()
      if (active !== i) return
      output ??= new PreviewOutput(ctx.destination, results[pair].versions, stop)
      output.switchTo(i, 0.5)
    }
  })
  byId('probe').textContent = JSON.stringify(results.map(({ metrics, rms }) => ({ metrics, rms })))
  document.body.dataset.ready = 'true'
}
init().catch(e => { document.body.dataset.ready = 'error'; status.textContent = e.message })
