// Визуализатор «На ползунке»: рисунок и прогресс — одна полоса. Пройденная часть залита акцентом,
// остальная — тот же рисунок, но тусклый. Без DOM и без Svelte: рисует на любом CanvasRenderingContext2D.
// Живые уровни даёт Wave.svelte; пауза и «меньше движения» рисуют `seededLevels`.

/** bars — столбики со дна; area — плавная заливка со дна (подпись «Волна» в настройках). */
export type SeekVizLook = 'bars' | 'area'

export interface SeekVizColors {
  /** Пройденная часть (акцент темы / цвет обложки). */
  played: string
  /** Непройденная: цвет текста, он же рисуется с прозрачностью `restAlpha`. */
  rest: string
  restAlpha: number
  /** Метка текущего места. */
  head: string
}

const BAR = 3
const GAP = 2
/** Основание (линия прогресса) и воздух над ним. */
const BASE = 2
const PAD = 2

let scratch = new Float32Array(0)

/** Растягивает уровни на `count` столбиков линейной интерполяцией (буфер общий — только читать). */
export function resample(levels: ArrayLike<number>, count: number): Float32Array {
  if (scratch.length < count) scratch = new Float32Array(count)
  const out = scratch
  const n = levels.length
  for (let i = 0; i < count; i++) {
    if (n === 0) {
      out[i] = 0
      continue
    }
    const x = (i / Math.max(1, count - 1)) * (n - 1)
    const a = Math.floor(x)
    const b = Math.min(n - 1, a + 1)
    out[i] = levels[a] + (levels[b] - levels[a]) * (x - a)
  }
  return out
}

/**
 * Следит за пиком и приводит уровни к 0…1 так, чтобы самое громкое место занимало почти всю высоту:
 * тихий трек не превращается в плоскую ленту. Пик оседает вдвое за `settleMs`, а всплеск поднимает
 * его сразу. `floor` — ниже этого пик не падает, чтобы шум тишины не растягивался на всю высоту.
 */
export function createNormalizer(floor = 0.12, settleMs = 6000) {
  let peak = floor
  let at = -1
  return {
    /** Умножитель для уровней кадра; `framePeak` — самый большой уровень этого кадра. */
    gain(framePeak: number, now: number): number {
      const dt = at < 0 ? 0 : Math.max(0, now - at)
      at = now
      peak = Math.max(floor, peak * Math.pow(0.5, dt / settleMs))
      if (framePeak > peak) peak = framePeak
      return 1 / peak
    },
    reset() {
      peak = floor
      at = -1
    },
  }
}

/**
 * Постоянный для трека рисунок (из его `ref`): для «меньше движения» и когда живого спектра нет.
 * Значения 0.2…0.9, соседние связаны — получается плавная «гряда», а не шум.
 */
export function seededLevels(ref: string, count: number): Float32Array {
  let seed = 0
  for (const ch of ref || 'sonar') seed = (seed * 31 + ch.charCodeAt(0)) >>> 0
  const out = new Float32Array(count)
  const phase = ((seed >>> 4) % 628) / 100
  for (let i = 0; i < count; i++) {
    seed = (seed * 1103515245 + 12345) >>> 0
    const r = (seed >>> 8) / 0xffffff
    const swell = 0.5 + 0.5 * Math.sin(i * 0.23 + phase) * Math.sin(i * 0.071 + phase * 0.5)
    out[i] = 0.2 + 0.7 * (0.65 * swell + 0.35 * r)
  }
  return out
}

/** Сколько столбиков помещается в ширину `w`. */
export function barCount(w: number): number {
  return Math.max(8, Math.floor((w + GAP) / (BAR + GAP)))
}

/**
 * Один кадр. `levels` — уровни 0…1 уже нормализованные, `progress` — доля трека 0…1. Холст в логических
 * пикселях: `g` уже масштабирован под dpr.
 */
export function drawSeekViz(
  g: CanvasRenderingContext2D,
  w: number,
  h: number,
  levels: ArrayLike<number>,
  progress: number,
  look: SeekVizLook,
  c: SeekVizColors,
) {
  if (w < 1 || h < BASE + PAD + 2) return
  const p = Math.min(1, Math.max(0, Number.isFinite(progress) ? progress : 0))
  const px = p * w
  const n = look === 'area' ? levels.length : barCount(w)
  const v = look === 'area' ? levels : resample(levels, n)
  const mid = h - BASE - 1
  const room = mid - PAD

  const shape = () => {
    g.beginPath()
    if (look === 'area') {
      const step = w / (n - 1)
      const y = (i: number) => mid - Math.max(0.03, v[i]) * room
      g.moveTo(0, mid)
      g.lineTo(0, y(0))
      for (let i = 1; i < n; i++) g.quadraticCurveTo((i - 1) * step, y(i - 1), (i - 0.5) * step, (y(i - 1) + y(i)) / 2)
      g.lineTo(w, y(n - 1))
      g.lineTo(w, mid)
      g.closePath()
      return
    }
    const bw = Math.max(1, (w - GAP * (n - 1)) / n)
    for (let i = 0; i < n; i++) {
      const hh = Math.max(2, v[i] * room)
      g.roundRect(i * (bw + GAP), mid - hh, bw, hh, Math.min(bw / 2, 2))
    }
  }

  g.clearRect(0, 0, w, h)
  g.fillStyle = c.rest
  g.globalAlpha = c.restAlpha
  shape()
  g.fill()
  g.fillRect(0, h - BASE, w, BASE)
  g.globalAlpha = 1
  if (px > 0) {
    g.save()
    g.beginPath()
    g.rect(0, 0, px, h)
    g.clip()
    g.fillStyle = c.played
    shape()
    g.fill()
    g.fillRect(0, h - BASE, w, BASE)
    g.restore()
    // метка текущего места
    g.fillStyle = c.head
    g.beginPath()
    g.roundRect(Math.min(w - 2, Math.max(0, px - 1)), 0, 2, h, 1)
    g.fill()
  }
}
