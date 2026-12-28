// Форма «Плавного» вычисляется при сборке, аудиодвижок не попадает в браузер.
import { curvesFor, paramsAt } from '../../../windows/src/player/blend/curves'
import { clip } from './transition-demo'

const tempoA = 87
const tempoB = 130
const bars = clip.blend * tempoA / 240
const outMs = (clip.start + clip.enterAt) * 1000
const curves = curvesFor({
  kind:'smooth', sync:false, bars, outMs, endAMs:outMs + clip.blend * 1000,
  inMs:clip.incoming * 1000, inAtBar:0, tempoA, tempoB, beatRatio:1, shift:0,
  gainDb:0, cutOutMs:0, cutInMs:0, score:0,
  parts:{tempo:0,key:0,energy:0,phrases:0,cut:0,vocal:0,fit:0,rating:0},
}, 22050)

export function curve(deck: 0|1) {
  return Array.from({length:121},(_,i)=>{
    const phase=Math.min(1,Math.max(0,(i*clip.seconds/120-clip.enterAt)/clip.blend))
    const gain=paramsAt(curves,phase*bars)[deck === 0 ? 'a' : 'b'].gain
    return (i===0?'M':'L')+(i*3)+','+(42-gain*33).toFixed(2)
  }).join(' ')
}
