// Карточка строк «как Genius» (docs/PACK_2.md §5): размытая обложка, строки белыми плашками, внизу обложка,
// «Название — Исполнитель», знак Sonar и мелко короткая ссылка. Раскладка — lyric-card-layout.ts (та же, что на iPhone).
import logoRaw from '../assets/logo-mark.svg?raw'
import { fontFamily, loadFonts, loadImage } from './recap-draw'
import { LYRIC_CARD, LYRIC_TEXT_WIDTH, layoutLyricCard, type LyricCardFormat } from './lyric-card-layout'

export interface LyricCardInput {
  lines: string[]
  title: string
  artist: string
  cover: string | null
  /** Короткая ссылка трека без `https://`; нет — строки ссылки нет. */
  link: string | null
  format: LyricCardFormat
}

const PAD = (1080 - LYRIC_TEXT_WIDTH) / 2
const TEXT_WEIGHT = 700
const ROW_LINE = 1.32
const PLATE_PAD_X = 0.32
const LINE_GAP = 0.55
const FOOT_COVER = 120
const FOOT_BOTTOM = 112
const MARK = 64
const BLUR = 64
const SHADE = 0.42
const FALLBACK_BG = '#1b1b1f'

const LOGO_D = /\sd="([^"]+)"/.exec(logoRaw)?.[1] ?? ''
const LOGO_VIEW = (/viewBox="([^"]+)"/.exec(logoRaw)?.[1] ?? '0 0 24 24').split(/\s+/).map(Number)

type Ctx = OffscreenCanvasRenderingContext2D

function cover(g: Ctx, img: CanvasImageSource & { width: number; height: number }, w: number, h: number) {
  // обложка с запасом по краям: размытие иначе тянет внутрь прозрачную кайму
  const k = Math.max(w / img.width, h / img.height) * 1.15
  const dw = img.width * k
  const dh = img.height * k
  g.drawImage(img, (w - dw) / 2, (h - dh) / 2, dw, dh)
}

function background(g: Ctx, img: HTMLImageElement | null, w: number, h: number) {
  g.fillStyle = FALLBACK_BG
  g.fillRect(0, 0, w, h)
  if (img) {
    g.save()
    g.filter = `blur(${BLUR}px) saturate(1.2)`
    cover(g, img, w, h)
    g.restore()
  }
  g.fillStyle = `rgba(0, 0, 0, ${SHADE})`
  g.fillRect(0, 0, w, h)
}

/** Обрезать по ширине с «…». */
function fit(g: Ctx, text: string, max: number): string {
  if (g.measureText(text).width <= max) return text
  const chars = Array.from(text)
  while (chars.length && g.measureText(chars.join('').trimEnd() + '…').width > max) chars.pop()
  return chars.join('').trimEnd() + '…'
}

function plates(g: Ctx, font: string, rows: string[][], size: number, top: number) {
  const rowH = size * ROW_LINE
  const padX = size * PLATE_PAD_X
  g.font = `${TEXT_WEIGHT} ${size}px ${font}`
  g.textBaseline = 'middle'
  let y = top
  for (const line of rows) {
    for (const row of line) {
      const w = g.measureText(row).width
      g.fillStyle = '#fff'
      g.beginPath()
      g.roundRect(PAD - padX, y, w + padX * 2, rowH, size * 0.14)
      g.fill()
      g.fillStyle = '#111'
      g.fillText(row, PAD, y + rowH / 2 + size * 0.04)
      y += rowH
    }
    y += size * LINE_GAP
  }
}

function blockHeight(rows: string[][], size: number): number {
  const count = rows.reduce((n, r) => n + r.length, 0)
  return count * size * ROW_LINE + Math.max(0, rows.length - 1) * size * LINE_GAP
}

function mark(g: Ctx, x: number, y: number) {
  if (!LOGO_D) return
  const [, , vw = 24, vh = 24] = LOGO_VIEW
  g.save()
  g.translate(x, y)
  g.scale(MARK / vw, MARK / vh)
  g.fillStyle = '#fff'
  g.fill(new Path2D(LOGO_D), 'evenodd')
  g.restore()
}

function footer(g: Ctx, font: string, input: LyricCardInput, img: HTMLImageElement | null, w: number, h: number) {
  const top = h - FOOT_BOTTOM - FOOT_COVER
  g.save()
  g.beginPath()
  g.roundRect(PAD, top, FOOT_COVER, FOOT_COVER, 16)
  g.clip()
  if (img) g.drawImage(img, PAD, top, FOOT_COVER, FOOT_COVER)
  else {
    g.fillStyle = 'rgba(255, 255, 255, 0.16)'
    g.fillRect(PAD, top, FOOT_COVER, FOOT_COVER)
  }
  g.restore()

  const x = PAD + FOOT_COVER + 32
  const max = w - PAD - MARK - 32 - x
  g.textBaseline = 'alphabetic'
  g.fillStyle = '#fff'
  g.font = `700 38px ${font}`
  g.fillText(fit(g, input.title, max), x, top + 52)
  g.fillStyle = 'rgba(255, 255, 255, 0.72)'
  g.font = `500 32px ${font}`
  g.fillText(fit(g, input.artist, max), x, top + 98)
  mark(g, w - PAD - MARK, top + (FOOT_COVER - MARK) / 2)

  if (input.link) {
    g.fillStyle = 'rgba(255, 255, 255, 0.55)'
    g.font = `500 24px ${font}`
    g.textAlign = 'center'
    g.fillText(input.link, w / 2, h - 44)
    g.textAlign = 'start'
  }
}

/** Нарисовать карточку и отдать PNG. */
export async function lyricCardPng(input: LyricCardInput): Promise<Blob> {
  const spec = LYRIC_CARD[input.format]
  const font = fontFamily()
  await loadFonts(font)
  const img = input.cover ? await loadImage(input.cover) : null
  const canvas = new OffscreenCanvas(spec.width, spec.height)
  const g = canvas.getContext('2d')
  if (!g) throw new Error('Не удалось нарисовать картинку')

  const layout = layoutLyricCard(input.lines, input.format, (text, size) => {
    g.font = `${TEXT_WEIGHT} ${size}px ${font}`
    return g.measureText(text).width
  })
  background(g, img, spec.width, spec.height)
  // строки — по центру между верхним краем и подвалом
  const area = spec.height - FOOT_BOTTOM - FOOT_COVER - 48
  const top = Math.max(PAD, (area - blockHeight(layout.plates, layout.size)) / 2)
  plates(g, font, layout.plates, layout.size, top)
  footer(g, font, input, img, spec.width, spec.height)
  return canvas.convertToBlob({ type: 'image/png' })
}

/** Имя файла: «Sonar - Исполнитель - Название» без запрещённых в Windows знаков. */
export function lyricCardName(artist: string, title: string): string {
  return `Sonar - ${artist} - ${title}`.replace(/[\\/:*?"<>|\u0000-\u001f]+/g, ' ').replace(/\s+/g, ' ').trim().slice(0, 120)
}
