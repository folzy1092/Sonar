import {duration, paths, signal, type Width} from '../lib/transition-demo'

export function setupTransition(root: HTMLElement) {
  const button = root.querySelector<HTMLButtonElement>('.listen')!
  const choices = root.querySelectorAll<HTMLButtonElement>('[data-width]')
  const lines = root.querySelectorAll<SVGPathElement>('.graph path')
  const cursor = root.querySelector<SVGLineElement>('line')!
  const timer = root.querySelector('output')!
  const warning = root.querySelector<HTMLElement>('[role=status]')!
  const reduced = window.matchMedia('(prefers-reduced-motion: reduce)')
  let width: Width = 4
  let ctx: AudioContext | undefined
  let node: AudioBufferSourceNode | undefined
  let frame = 0
  let sequence = 0

  function stop() {
    sequence++
    cancelAnimationFrame(frame)
    if (node) {
      node.onended = null
      node.stop()
      node.disconnect()
      node = undefined
    }
    if (ctx && ctx.state !== 'closed') void ctx.close().catch(()=>{})
    ctx = undefined
    timer.value = '0:00 / 0:05'
    cursor.setAttribute('opacity','0')
    root.classList.remove('playing')
    button.setAttribute('aria-label',root.dataset.start!)
  }

  async function start() {
    const id = ++sequence
    warning.hidden = true
    root.classList.add('playing')
    button.setAttribute('aria-label',root.dataset.stop!)
    try {
      const audio = ctx = new AudioContext()
      if (audio.state !== 'running') await audio.resume()
      if (id !== sequence) return
      const buffer = audio.createBuffer(1, Math.round(duration*audio.sampleRate), audio.sampleRate)
      signal(buffer.getChannelData(0), audio.sampleRate, width)
      const source = node = audio.createBufferSource()
      source.buffer = buffer
      source.connect(audio.destination)
      source.onended = () => { if (id===sequence) stop() }
      const began = audio.currentTime
      source.start(began)
      const progress = () => {
        if (id !== sequence) return
        const seconds = Math.min(duration, audio.currentTime - began)
        timer.value = '0:0'+Math.floor(seconds)+' / 0:05'
        cursor.setAttribute('opacity',reduced.matches ? '0' : '.82')
        cursor.setAttribute('transform','translate('+(seconds / duration * 250)+' 0)')
        frame = requestAnimationFrame(progress)
      }
      progress()
    } catch {
      if (id !== sequence) return
      stop()
      warning.hidden = false
    }
  }

  for (const option of choices) option.addEventListener('click',() => {
    const next = option.dataset.width === '1' ? 1 : 4
    if (next === width) return
    stop()
    width = next
    const curves = paths(width)
    lines.forEach((line,i) => line.setAttribute('d',curves[i]))
    choices.forEach(s => s.setAttribute('aria-pressed',String(s === option)))
  })
  button.addEventListener('click',()=>root.classList.contains('playing') ? stop() : void start())
  window.addEventListener('pagehide',stop)
  document.addEventListener('visibilitychange',()=>{ if (document.hidden) stop() })
  root.querySelector<HTMLElement>('.controls')!.hidden = false
  root.querySelector<HTMLElement>('.static')!.hidden = true
}
