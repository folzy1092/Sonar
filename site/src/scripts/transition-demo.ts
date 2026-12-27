import { clip, frameAt, clock } from '../lib/transition-demo'

/** Titles and cursor use the media clock, never a wall-clock simulation. */
export function setupTransition(root: HTMLElement) {
  const bar = root.querySelector<HTMLInputElement>('input')!
  const button = root.querySelector<HTMLButtonElement>('.listen')!
  const out = root.querySelector<HTMLOutputElement>('output')!
  const sourcePos=root.querySelector<HTMLElement>('.source-pos')!
  const name=root.querySelector<HTMLElement>('[data-now]')!
  const audio=root.querySelector('audio')!
  const warning=root.querySelector<HTMLElement>('[role=status]')!
  let position=0, requested=false, generation=0, pendingSeek:number|undefined, raf=0
  const reduce=matchMedia('(prefers-reduced-motion: reduce)')
  function paint(value: number) {
    const {pos,incoming,trackTime,progress}=frameAt(value)
    position=pos
    root.classList.toggle('incoming',incoming)
    root.style.setProperty('--position',`${progress*100}%`)
    const title=incoming?'7 stars':'no one'
    const trackClock=clock(trackTime), display=`${clock(pos)} / ${clock(clip.seconds)}`
    if(name.textContent!==title)name.textContent=title
    if(sourcePos.textContent!==trackClock)sourcePos.textContent=trackClock
    if(Math.abs(bar.valueAsNumber-pos)>=.01)bar.value=String(pos)
    if(out.value!==display)out.value=display
    if(bar.getAttribute('aria-valuetext')!==display)bar.setAttribute('aria-valuetext',display)
  }
  function stop() {
    generation++; requested=false
    audio.pause()
    cancelAnimationFrame(raf)
    root.classList.remove('playing')
    button.setAttribute('aria-label',root.dataset.start!)
  }
  function sample() {
    cancelAnimationFrame(raf)
    if(audio.paused||!requested)return
    if(pendingSeek===undefined)paint(audio.currentTime)
    if(!reduce.matches)raf=requestAnimationFrame(sample)
  }
  function failed() {
    stop(); warning.hidden=false
  }
  button.addEventListener('click', async () => {
    if(requested){stop();return}
    const id=++generation
    warning.hidden=true
    // MP3 decoders do not all count encoder padding in duration. Treat an
    // end-scrub as replay even if a timeupdate rounded the endpoint down.
    if(audio.ended || position>=clip.seconds-.05 || (Number.isFinite(audio.duration) && audio.duration-audio.currentTime<.05)){
      pendingSeek=0;paint(0)
    }
    if(!audio.hasAttribute('src')||audio.error){
      pendingSeek=position
      audio.src=audio.dataset.src!
    }else if(pendingSeek!==undefined && audio.readyState>=1){
      audio.currentTime=pendingSeek;pendingSeek=undefined
    }
    requested=true
    root.classList.add('playing')
    button.setAttribute('aria-label',root.dataset.stop!)
    try{await audio.play();if(id===generation)sample()}catch{if(id===generation)failed()}
  })
  bar.addEventListener('input',()=>{
    paint(bar.valueAsNumber>=Math.floor(clip.seconds*100)/100 ? clip.seconds : bar.valueAsNumber)
    if(audio.readyState>=1){pendingSeek=undefined;audio.currentTime=position}
    else pendingSeek=position
  })
  audio.addEventListener('loadedmetadata',()=>{
    if(pendingSeek!==undefined){audio.currentTime=Math.min(pendingSeek,audio.duration||clip.seconds);pendingSeek=undefined}
  })
  audio.addEventListener('timeupdate',()=>{if(pendingSeek===undefined)paint(audio.currentTime)})
  audio.addEventListener('ended',()=>{stop();paint(clip.seconds)})
  audio.addEventListener('error',failed)
  reduce.addEventListener('change',sample)
  document.addEventListener('visibilitychange',()=>{if(document.hidden)stop()})
  window.addEventListener('pagehide',stop)
  root.querySelector<HTMLElement>('.transport')!.hidden=false
}
