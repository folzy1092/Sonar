import { duration, paths, signal, type Curve, type Width } from '../lib/transition-demo'

export function setupTransition(root: HTMLElement) {
  const button = root.querySelector<HTMLButtonElement>('.listen')!
  const widths = root.querySelectorAll<HTMLButtonElement>('[data-width]')
  const shapes = root.querySelectorAll<HTMLButtonElement>('[data-curve]')
  const lines = root.querySelectorAll<SVGPathElement>('.graph path')
  const cursor = root.querySelector('line')!
  const timer = root.querySelector('output')!
  const level = root.querySelector<HTMLElement>('.level')!
  const warning = root.querySelector<HTMLElement>('[role=status]')!
  const reduced = window.matchMedia('(prefers-reduced-motion: reduce)')
  let width: Width = 4
  let curve: Curve = 'smooth'
  let ctx: AudioContext | undefined
  let node: AudioBufferSourceNode | undefined
  let gains: Record<Curve, GainNode> | undefined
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
    gains = undefined
    if (ctx && ctx.state !== 'closed') void ctx.close().catch(() => {})
    ctx = undefined
    timer.value = '0:00 / 0:05'
    cursor.setAttribute('opacity', '0')
    root.classList.remove('playing')
    button.setAttribute('aria-label', root.dataset.start!)
  }

  async function start() {
    const id = ++sequence
    warning.hidden = true
    root.classList.add('playing')
    button.setAttribute('aria-label', root.dataset.stop!)
    try {
      const audio = ctx = new AudioContext()
      if (audio.state !== 'running') await audio.resume()
      if (id !== sequence) return
      // Обе версии находятся в одном буфере. Каналы синхронны по сэмплам,
      // каждый идёт на оба динамика, выбор формы не перематывает пример.
      const buffer = audio.createBuffer(2, Math.round(duration * audio.sampleRate), audio.sampleRate)
      const source = audio.createBufferSource()
      const split = audio.createChannelSplitter(2)
      gains = { smooth: audio.createGain(), linear: audio.createGain() }
      for (const [i, kind] of (['smooth', 'linear'] as const).entries()) {
        signal(buffer.getChannelData(i), audio.sampleRate, width, kind)
        const gain = gains[kind]
        gain.gain.value = Number(curve === kind)
        split.connect(gain, i)
        gain.connect(audio.destination)
      }
      source.buffer = buffer
      source.connect(split)
      source.onended = () => { if (id === sequence) stop() }
      const began = audio.currentTime
      source.start(began)
      node = source
      const progress = () => {
        if (id !== sequence) return
        const seconds = Math.min(duration, audio.currentTime - began)
        const text = '0:0' + Math.floor(seconds) + ' / 0:05'
        if (timer.value !== text) timer.value = text
        cursor.setAttribute('opacity', reduced.matches ? '0' : '.82')
        if (!reduced.matches) cursor.setAttribute('transform', 'translate(' + (seconds / duration * 250) + ' 0)')
        frame = requestAnimationFrame(progress)
      }
      progress()
    } catch {
      if (id !== sequence) return
      stop()
      warning.hidden = false
    }
  }

  function draw() {
    const curves = paths(width, curve)
    lines.forEach((line, i) => line.setAttribute('d', curves[i]))
  }

  for (const option of shapes) option.addEventListener('click', () => {
    const next = option.dataset.curve === 'linear' ? 'linear' : 'smooth'
    if (next === curve) return
    curve = next
    if (ctx && gains) {
      const now = ctx.currentTime
      // Короткая рампа убирает щелчок даже при нескольких быстрых переключениях.
      gains.smooth.gain.setTargetAtTime(Number(curve === 'smooth'), now, .006)
      gains.linear.gain.setTargetAtTime(Number(curve === 'linear'), now, .006)
    }
    level.textContent = option.dataset.level!
    shapes.forEach(s => s.setAttribute('aria-pressed', String(s === option)))
    draw()
  })
  for (const option of widths) option.addEventListener('click', () => {
    const next = option.dataset.width === '1' ? 1 : 4
    if (next === width) return
    stop()
    width = next
    widths.forEach(s => s.setAttribute('aria-pressed', String(s === option)))
    draw()
  })
  button.addEventListener('click', () => root.classList.contains('playing') ? stop() : void start())
  window.addEventListener('pagehide', stop)
  document.addEventListener('visibilitychange', () => { if (document.hidden) stop() })
  root.querySelector<HTMLElement>('.controls')!.hidden = false
  root.querySelector<HTMLElement>('.static')!.hidden = true
}
