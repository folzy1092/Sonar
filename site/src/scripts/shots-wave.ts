// Волны в макете экранов (`Shots.astro`): все холсты `[data-mock-wave]` секции рисует один цикл, 30 кадров/с.
// Секция вне экрана или вкладка в фоне — стоит; «Меньше движения» — один неподвижный кадр.
import { waveLevel } from '../lib/mock-wave'

const FRAME_MS = 1000 / 30
const STILL_TIME = 2.4

interface Wave {
  readonly canvas: HTMLCanvasElement
  readonly ctx: CanvasRenderingContext2D
  readonly cols: number
  width: number
  height: number
  step: number
  rows: number
  color: string
}

export function mountShotsWaves(stage: HTMLElement): void {
  const reduce = window.matchMedia('(prefers-reduced-motion: reduce)')
  const waves: Wave[] = []
  for (const canvas of stage.querySelectorAll<HTMLCanvasElement>('canvas[data-mock-wave]')) {
    const ctx = canvas.getContext('2d')
    if (ctx) waves.push({ canvas, ctx, cols: Number(canvas.dataset.cols) || 40, width: 0, height: 0, step: 8, rows: 0, color: '#fff' })
  }
  if (waves.length === 0) return

  let visible = false
  let raf = 0
  let last = 0
  const epoch = performance.now() / 1000

  const resize = (w: Wave) => {
    const rect = w.canvas.getBoundingClientRect()
    const dpr = Math.min(2, window.devicePixelRatio || 1)
    w.width = rect.width
    w.height = rect.height
    w.canvas.width = Math.round(rect.width * dpr)
    w.canvas.height = Math.round(rect.height * dpr)
    w.ctx.setTransform(dpr, 0, 0, dpr, 0, 0)
    w.step = rect.width / w.cols
    w.rows = Math.max(2, Math.round(rect.height / w.step))
    w.color = getComputedStyle(w.canvas).color
  }

  const draw = (w: Wave, t: number) => {
    w.ctx.clearRect(0, 0, w.width, w.height)
    if (w.width === 0 || w.height === 0) return
    const maxR = w.step * 0.46
    const offsetY = (w.height - (w.rows - 1) * w.step) / 2
    w.ctx.beginPath()
    for (let row = 0; row < w.rows; row++) {
      for (let col = 0; col < w.cols; col++) {
        const r = maxR * waveLevel(col, row, w.cols, w.rows, t)
        if (r < 0.4) continue
        const x = (col + 0.5) * w.step
        const y = offsetY + row * w.step
        w.ctx.moveTo(x + r, y)
        w.ctx.arc(x, y, r, 0, Math.PI * 2)
      }
    }
    w.ctx.fillStyle = w.color
    w.ctx.fill()
  }

  const drawAll = (t: number) => waves.forEach((w) => draw(w, t))

  const loop = (ms: number) => {
    raf = requestAnimationFrame(loop)
    if (ms - last < FRAME_MS) return
    last = ms - ((ms - last) % FRAME_MS)
    drawAll(performance.now() / 1000 - epoch + STILL_TIME)
  }

  const sync = () => {
    const run = visible && !reduce.matches && !document.hidden
    if (run && !raf) raf = requestAnimationFrame(loop)
    if (!run && raf) {
      cancelAnimationFrame(raf)
      raf = 0
    }
  }

  const observer = new ResizeObserver((entries) => {
    for (const e of entries) {
      const w = waves.find((x) => x.canvas === e.target)
      if (w) resize(w)
    }
    drawAll(STILL_TIME)
  })
  waves.forEach((w) => observer.observe(w.canvas))
  new IntersectionObserver((entries) => {
    visible = entries.some((e) => e.isIntersecting)
    sync()
  }).observe(stage)
  document.addEventListener('visibilitychange', sync)
  reduce.addEventListener('change', () => {
    sync()
    if (reduce.matches) drawAll(STILL_TIME)
  })
}
