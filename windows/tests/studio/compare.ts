// Автономный стенд. Сигнал создаётся в браузере, сеть, файлы и плеер не используются.
import { plan } from '../../src/player/blend/planner'
import { drumClock, RATE, renderDrums } from './drum-render'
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

// D03. Импульсы 58/73 Гц разнесены по каналам. Меряем после реальных фильтров и хвоста.
async function drums() {
  const a = track('a',100,false), b = track('b',71,false)
  const options = { timing:{mode:'auto' as const}, lengthSec:10, cutSec:0, tempoTolPct:6,
    keyShift:false, rateA:1, rateB:1, linkedA:false, linkedB:false }
  const pick = (type: 'smooth'|'filter'|'auto'|'echo') => plan(a,b,{...options,type})[0]
  function kick(t: BlendAnalysis, channel: number, hz: number) {
    const data = new AudioBuffer({length:Math.ceil(t.durationMs * RATE/1000), sampleRate:RATE, numberOfChannels:2})
    const samples = data.getChannelData(channel)
    for (let i = 0; i < samples.length; i++) {
      const seconds = (i / RATE * t.bpm / 60 % 1) * 60 / t.bpm
      samples[i] = 0.6 * Math.sin(2 * Math.PI * hz * seconds) * Math.exp(-seconds * 11)
    }
    return data
  }
  const left = kick(a,0,58), right = kick(b,1,73)
  const results = []
  for (const type of ['filter','smooth','echo','auto'] as const) {
    const p = pick(type)
    if (!p || p.sync || p.inMs !== 0 || p.endAMs !== a.endMs) throw Error('Разные точки сравнения ' + type)
    const choice = {plan:p,bpmA:a.bpm,bpmB:b.bpm}
    const curves = curvesFor(p,RATE/2)
    const cue = drumClock(choice,curves.endBar,keyBars(curves,0,curves.endBar)).find(x=>x.bar===p.inAtBar)!.time
    const signal = await renderDrums(choice,left,right)
    const x = signal.getChannelData(0), y = signal.getChannelData(1)
    const step = RATE/40
    let overlapMs = 0, first = -1, total = 0
    for (let i = Math.round(cue * RATE); i + step <= x.length; i += step) {
      let l = 0, r = 0
      for (let j = i; j < i + step; j++) {
        l += x[j] ** 2
        r += y[j] ** 2
      }
      const common = Math.sqrt(Math.min(l,r)/step)
      total += common * 25
      if (common >= 0.02) overlapMs += 25
      if (first < 0 && Math.sqrt(r/step) >= 0.02) first = Math.round((i/RATE - cue)*1000)
    }
    results.push({type,kind:p.kind,bars:p.bars,join:p.inAtBar,overlapMs,first,common:total})
  }
  return results
}

drums().then(rows => {
  document.getElementById('probe')!.textContent = JSON.stringify(rows)
  document.body.dataset.ready = 'true'
}).catch(error => {
  document.getElementById('status')!.textContent = String(error)
  document.body.dataset.ready = 'false'
})
