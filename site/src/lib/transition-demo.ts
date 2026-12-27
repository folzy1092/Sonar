// The owner's short, two-source edit, aligned to the recorded UI. The source
// position and the video's relative time are different clocks. No video audio.
import edit from '../../data/transition-demo.json'
export const clip = Object.freeze(edit)
export const demoUrl = edit.file
export function frameAt(time: number) {
  const pos = Number.isFinite(time) ? Math.min(clip.seconds, Math.max(0, time)) : 0
  const incoming=pos>=clip.handoff
  return { pos, incoming, trackTime:incoming?clip.incoming+pos-clip.enterAt:clip.start+pos, progress:pos / clip.seconds }
}
export function clock(seconds: number) {
  const s = Math.floor(seconds)
  return `${Math.floor(s/60)}:${String(s%60).padStart(2,'0')}`
}
export function curve(deck: 0|1) {
  return Array.from({length:121},(_,i)=>{
    const phase=Math.min(1,Math.max(0,(i*clip.seconds/120-clip.enterAt)/clip.blend))
    const gain=deck===0?Math.cos(phase*Math.PI/2):Math.sin(phase*Math.PI/2)
    return (i===0?'M':'L')+(i*3)+','+(42-gain*33).toFixed(2)
  }).join(' ')
}
