import { reducedMotion } from './motion'

type Stage = 'list'|'open'|'close'
type Frame = {left:number;top:number;width:number;radius:number}
const mini = '.player-slot [data-fx-cover] .cover'
const full = '.fs .col > .art .cover'
let interrupt: (()=>void) | null = null

export function coverFrame(a:Frame,b:Frame,fraction:number): Frame {
  const k = Math.max(0, Math.min(1, fraction))
  const t = k*k*(3-2*k)
  const mix = (from:number,to:number) => from + (to-from)*t
  return { left:mix(a.left,b.left), top:mix(a.top,b.top), width:mix(a.width,b.width), radius:mix(a.radius,b.radius) }
}

function bounds(el:HTMLElement) {
  const rect = el.getBoundingClientRect()
  const css = getComputedStyle(el).borderTopLeftRadius
  const radius = (parseFloat(css)||0)*(css.endsWith('%') ? rect.width/100 : 1)
  return {left:rect.left,top:rect.top,width:rect.width,radius}
}

/** Снимок уже доступной обложки. Не открывает источник повторно и не читает пиксели из холста. */
function draw(context:CanvasRenderingContext2D,img:HTMLImageElement) {
  const w = img.naturalWidth, h = img.naturalHeight, side = Math.min(w,h)
  if (!side) return false
  const size = Math.min(640,side)
  context.canvas.width = context.canvas.height = size
  try {
    context.drawImage(img,(w-side)/2,(h-side)/2,side,side,0,0,size,size)
    return true
  } catch {
    // Браузер мог уже выгрузить декодированное изображение.
    return false
  }
}

/** Переход не владеет транспортом и никогда не откладывает нажатие, смену трека или закрытие. */
export function moveCover(stage:Stage, current:()=>boolean, row?:EventTarget|null) {
  interrupt?.()
  if (typeof document==='undefined' || reducedMotion() || document.hidden || typeof requestAnimationFrame!=='function') return
  const origin = stage==='list' ? (row instanceof Element ? row.querySelector<HTMLElement>('.art .cover') : null)
    : document.querySelector<HTMLElement>(stage==='open'?mini:full)
  const image = origin?.querySelector<HTMLImageElement>('img.loaded:last-of-type')
  if (!origin || !image?.complete || origin.closest('[inert]') && stage==='list') return
  const from = bounds(origin)
  if (from.width<1 || from.top+from.width<=0 || from.top>=innerHeight) return

  const canvas = document.createElement('canvas')
  const ctx = canvas.getContext('2d')
  if (!ctx || !draw(ctx,image)) return
  canvas.dataset.coverJourney = stage
  canvas.setAttribute('aria-hidden','true')
  canvas.style.cssText='position:fixed;left:0;top:0;pointer-events:none;z-index:51;transform-origin:0 0'
  const events = new AbortController()
  let raf = 0
  let start = 0
  let target:HTMLElement | null = null
  let sharp = false
  function stop() {
    events.abort()
    cancelAnimationFrame(raf)
    canvas.remove()
    origin?.removeAttribute('data-cover-transit')
    target?.removeAttribute('data-cover-transit')
    if (interrupt===stop) interrupt = null
  }
  function frame(now:number) {
    if (!current() || reducedMotion() || document.hidden) return stop()
    const dest = document.querySelector<HTMLElement>(stage==='open'?full:mini)
    if (!dest || (target && target!==dest)) return stop()
    const to = bounds(dest)
    if (to.width<1 || to.top>innerHeight+to.width || to.left+to.width<0) return stop()
    if (!target) {
      target = dest
      start = now
      if (stage!=='list') origin!.dataset.coverTransit = ''
      target.dataset.coverTransit = ''
      document.body.append(canvas)
    }
    const fraction = (now-start)/(stage==='list'?390:340)
    if (fraction >= 1) return stop()
    // Точка назначения двигается и сама, когда нижняя панель впервые входит в окно.
    const rect = coverFrame(from,to,fraction)
    if (!sharp && stage==='open') {
      const large = dest.querySelector<HTMLImageElement>('img.loaded:last-of-type')
      if (large?.complete) {
        sharp = draw(ctx!,large)
        if (!sharp) return stop()
      }
    }
    canvas.style.width = canvas.style.height = rect.width+'px'
    canvas.style.transform = 'translate3d('+rect.left+'px,'+rect.top+'px,0)'
    canvas.style.borderRadius = rect.radius+'px'
    raf = requestAnimationFrame(frame)
  }
  interrupt = stop
  for (const event of ['pointerdown','wheel','keydown','resize','blur','pagehide'])
    window.addEventListener(event,stop,{capture:event!=="blur",passive:true,signal:events.signal})
  document.addEventListener('visibilitychange',stop,{signal:events.signal})
  raf = requestAnimationFrame(frame)
}
