<script lang="ts">
  // Поле точек на экране приветствия (lib/welcome-field.ts): две волны от центра при появлении, потом стоит.
  // «Меньше движения» — сразу стоит. Цвет точек — цвет текста темы. Живое место экрана одно, поэтому без
  // курсора и музыки: это знак Sonar, а не фон.
  import { reducedMotion } from '../lib/motion'
  import { FIELD_END_MS, dotLook, makeDots, parseRgb, reach } from '../lib/welcome-field'

  let canvas: HTMLCanvasElement | undefined = $state()

  // $effect, а не onMount: `bind:this` проставляется уже после монтирования
  $effect(() => {
    const el = canvas
    const ctx = el?.getContext('2d')
    if (!el || !ctx) return
    let frame = 0
    let started = 0

    function draw(ms: number | null) {
      if (!el || !ctx) return
      const w = el.clientWidth
      const h = el.clientHeight
      const dpr = devicePixelRatio || 1
      el.width = Math.round(w * dpr)
      el.height = Math.round(h * dpr)
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0)
      const [r, g, b] = parseRgb(getComputedStyle(el).color)
      const maxR = reach(w, h)
      for (const dot of makeDots(w, h)) {
        const look = dotLook(dot, ms, maxR)
        if (look.alpha < 0.01) continue
        ctx.fillStyle = `rgba(${r},${g},${b},${look.alpha})`
        ctx.fillRect(look.x - look.size / 2, look.y - look.size / 2, look.size, look.size)
      }
    }

    function tick(now: number) {
      started ||= now
      const ms = now - started
      if (ms >= FIELD_END_MS) {
        draw(null)
        return
      }
      draw(ms)
      frame = requestAnimationFrame(tick)
    }

    if (reducedMotion()) draw(null)
    else frame = requestAnimationFrame(tick)

    // размер окна поменяли: сетка пересчитывается, волн второй раз нет
    const watch = new ResizeObserver(() => {
      cancelAnimationFrame(frame)
      draw(null)
    })
    watch.observe(el)
    return () => {
      cancelAnimationFrame(frame)
      watch.disconnect()
    }
  })
</script>

<canvas bind:this={canvas} aria-hidden="true"></canvas>

<style>
  canvas {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    color: var(--text);
    pointer-events: none;
  }
</style>
