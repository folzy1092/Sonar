<script lang="ts">
  // Волна под ползунком: спектр звука из AnalyserNode, плавная заливка,
  // басы слева. На паузе плавно опадает. Рисуется только пока страница открыта.
  // Бережёт процессор: не чаще `fps` кадров в секунду, окно в фоне — ни одного. «Меньше движения»
  // (системное или выключенные анимации) — спектр не рисуется вовсе: он весь из движения.
  // Режим `seek` («На ползунке») — другой: это сама полоса прогресса (seek-viz.ts); при «меньше движения»
  // она остаётся статичным рисунком трека.
  import { onMount } from 'svelte'
  import { readSpectrum } from './analyser'
  import { settings } from '../lib/settings.svelte'
  import { fx } from '../lib/track-fx.svelte'
  import { reducedMotion } from '../lib/motion'
  import { player } from './player.svelte'
  import { createNormalizer, drawSeekViz, seededLevels, type SeekVizColors } from './seek-viz'

  interface Props {
    height?: number
    /** Цвет заливки; по умолчанию — приглушённый серый страницы плеера. */
    color?: string
    /** Потолок кадров в секунду. */
    fps?: number
    /** «На ползунке»: рисунок и прогресс — одна полоса (seek-viz.ts), пройденное акцентом. */
    seek?: boolean
    /** Пока тянут ползунок: куда (мс) — метка идёт за пальцем, а не за плеером. */
    scrubMs?: number | null
  }
  let { height = 56, color: tint, fps = 60, seek = false, scrubMs = null }: Props = $props()

  const POINTS = 72
  let canvas: HTMLCanvasElement

  onMount(() => {
    const g = canvas.getContext('2d')!
    const color = tint ?? getComputedStyle(canvas).color
    const levels = new Float32Array(POINTS)
    let frame = 0
    let last = 0
    let still = false
    // размер и видимость — от наблюдателей, а не чтением clientWidth в каждом кадре: такое чтение
    // заставляет браузер пересчитывать раскладку на каждом кадре прокрутки (рывки «как на 30 к/с»)
    let w = canvas.clientWidth
    let h = canvas.clientHeight
    let onScreen = true
    const ro = new ResizeObserver(([e]) => {
      w = e.contentRect.width
      h = e.contentRect.height
    })
    ro.observe(canvas)
    const io = new IntersectionObserver(([e]) => (onScreen = e.isIntersecting))
    io.observe(canvas)

    // Цвета «На ползунке» берём из темы раз в полсекунды: акцент меняется вместе с обложкой
    const normalizer = createNormalizer()
    let colors: SeekVizColors = { played: '#f5f5f6', rest: '#f5f5f6', restAlpha: 0.2, head: '#f5f5f6' }
    let colorsAt = -Infinity
    let lastRef: string | undefined
    let stillKey = ''
    let silentDrawn = false
    const refreshColors = (now: number) => {
      if (now - colorsAt < 500) return
      colorsAt = now
      const cs = getComputedStyle(canvas)
      const accent = cs.getPropertyValue('--accent').trim()
      colors = { played: accent || '#f5f5f6', rest: cs.color, restAlpha: 0.2, head: cs.color }
    }

    // спектр → сглаженные уровни полос (общий для всех видов)
    const updateLevels = (now: number) => {
      // общий анализатор плеера (analyser.ts): null — музыка не играет или графа Web Audio нет
      const spectrum = readSpectrum(now)
      if (spectrum) {
        const { data, binHz: hz } = spectrum
        // логарифмическая шкала частот: ~40 Гц … ~14 кГц
        const lo = Math.max(1, Math.round(40 / hz))
        const hi = Math.min(data.length - 1, Math.round(14000 / hz))
        for (let i = 0; i < POINTS; i++) {
          const from = Math.round(lo * Math.pow(hi / lo, i / POINTS))
          const to = Math.max(from + 1, Math.round(lo * Math.pow(hi / lo, (i + 1) / POINTS)))
          let sum = 0
          for (let b = from; b < to; b++) sum += data[b]
          const v = sum / (to - from) / 255
          levels[i] += (v * v - levels[i]) * 0.35
        }
      } else {
        for (let i = 0; i < POINTS; i++) levels[i] *= 0.9
      }

      // «Сигнал»: при смене трека столбики гаснут в линию и вырастают (scaleY .08→1, 420 мс, сдвиг
      // 7 мс на столбик) — lib/track-fx.svelte.ts
      const grow = fx.barsStartedAt ? performance.now() - fx.barsStartedAt : Infinity
      if (grow < 420 + POINTS * 7) {
        for (let i = 0; i < POINTS; i++) {
          const k = Math.max(0, Math.min(1, (grow - i * 7) / 420))
          levels[i] *= 0.08 + 0.92 * (1 - Math.pow(1 - k, 3))
        }
      }
      let peak = 0
      for (let i = 0; i < POINTS; i++) peak = Math.max(peak, levels[i])
      return peak
    }

    const shown = new Float32Array(POINTS)
    const drawSeek = (now: number, dpr: number) => {
      const ref = player.current?.ref
      if (ref !== lastRef) {
        lastRef = ref
        normalizer.reset()
        stillKey = ''
      }
      const dur = player.durationMs || player.current?.duration_ms || 0
      const pos = scrubMs ?? player.frameMs(now)
      const progress = dur ? pos / dur : 0
      const px = Math.round(progress * w * dpr)
      refreshColors(now)
      const look = settings.get('player.visualizer_style') === 'bars' ? 'bars' : 'area'
      // перерисовка статичного вида — только когда сдвинулась метка или сменился цвет / вид
      const key = `${px}|${colors.played}|${colors.rest}|${look}`

      if (reducedMotion() || (!player.playing && ref)) {
        // «меньше движения» и пауза: постоянный для трека рисунок, а не плоская линия
        if (key === stillKey && !silentDrawn) return
        silentDrawn = false
        stillKey = key
        levels.fill(0)
        drawSeekViz(g, w, h, seededLevels(ref ?? '', POINTS), progress, look, colors)
        return
      }
      const peak = updateLevels(now)
      if (peak < 0.004) {
        // тишина (или нет трека): одна линия прогресса, и её незачем перерисовывать, пока метка стоит
        if (silentDrawn && key === stillKey) return
        silentDrawn = true
        stillKey = key
        shown.fill(0)
        drawSeekViz(g, w, h, shown, progress, look, colors)
        return
      }
      silentDrawn = false
      stillKey = ''
      const gain = normalizer.gain(peak, now)
      for (let i = 0; i < POINTS; i++) shown[i] = Math.min(1, levels[i] * gain)
      drawSeekViz(g, w, h, shown, progress, look, colors)
    }

    const draw = (now = performance.now()) => {
      frame = requestAnimationFrame(draw)
      // экономия ресурсов: окно в фоне — не рисуем
      if (!onScreen || document.documentElement.classList.contains('idle')) return
      if (now - last < 1000 / fps - 2) return
      last = now
      const dpr = window.devicePixelRatio || 1
      if (seek) {
        // размер холста сменился — он очистился, рисуем заново
        if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
          canvas.width = Math.round(w * dpr)
          canvas.height = Math.round(h * dpr)
          stillKey = ''
          silentDrawn = false
        }
        g.setTransform(dpr, 0, 0, dpr, 0, 0)
        drawSeek(now, dpr)
        return
      }
      if (reducedMotion()) {
        if (!still) g.clearRect(0, 0, canvas.width, canvas.height)
        still = true
        return
      }
      still = false
      if (canvas.width !== Math.round(w * dpr)) canvas.width = Math.round(w * dpr)
      if (canvas.height !== Math.round(h * dpr)) canvas.height = Math.round(h * dpr)
      g.setTransform(dpr, 0, 0, dpr, 0, 0)
      g.clearRect(0, 0, w, h)

      const peak = updateLevels(now)
      if (peak < 0.004) return // тишина — без полоски на дне

      if (settings.get('player.visualizer_style') === 'bars') {
        // столбцы: по одному на полосу частот, скруглённые, с зазором
        const gap = 3
        const bw = Math.max(2, (w - gap * (POINTS - 1)) / POINTS)
        g.fillStyle = color
        for (let i = 0; i < POINTS; i++) {
          const bh = Math.max(2, levels[i] * (h - 2))
          const x = i * (bw + gap)
          g.beginPath()
          g.roundRect(x, h - bh, bw, bh, Math.min(bw / 2, 3))
          g.fill()
        }
        return
      }
      // плавная кривая через середины отрезков
      const step = w / (POINTS - 1)
      const y = (i: number) => h - levels[i] * (h - 4)
      g.beginPath()
      g.moveTo(0, h)
      g.lineTo(0, y(0))
      for (let i = 1; i < POINTS; i++) {
        const xm = (i - 0.5) * step
        g.quadraticCurveTo((i - 1) * step, y(i - 1), xm, (y(i - 1) + y(i)) / 2)
      }
      g.lineTo(w, y(POINTS - 1))
      g.lineTo(w, h)
      g.closePath()
      g.fillStyle = color
      g.fill()
    }
    draw()
    return () => {
      cancelAnimationFrame(frame)
      ro.disconnect()
      io.disconnect()
    }
  })
</script>

<canvas bind:this={canvas} class:seek style:height="{height}px" aria-hidden="true"></canvas>

<style>
  canvas {
    display: block;
    width: 100%;
    color: rgba(163, 163, 171, 0.55);
  }
  /* «На ползунке»: цвет текста темы, прозрачность задаёт сам рисунок */
  canvas.seek {
    color: var(--text);
  }
</style>
