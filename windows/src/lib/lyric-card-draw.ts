// Карточка строк (docs/PACK_2.md §5): сверху резкая обложка, она растворяется в тёмный тон её же цвета, ниже —
// строки крупным набором слева, в подвале «Название, Исполнитель», знак Sonar и тихо короткая ссылка. Раскладка текста —
// lyric-card-layout.ts (та же, что на iPhone); цвета считаются из обложки так же, как у темы (`pickAccent`, OKLCH).
import logoRaw from '../assets/logo-mark.svg?raw'
import { oklchToRgb, pickAccent, rgbToOklch, type RGB } from '../theme/palette'
import { fontFamily, loadFonts, loadImage } from './recap-draw'
import { LYRIC_CARD, LYRIC_TEXT_WIDTH, cardCharacters, layoutLyricCard, type LyricCardFormat } from './lyric-card-layout'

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
const ROW_LINE = 1.14
const VERSE_GAP = 0.5
const FOOT_COVER = 104
const FOOT_BOTTOM = 96
const MARK = 56
/** Зазор между цитатой и подвалом. */
const QUOTE_FOOT_GAP = 64
/** Верхняя часть картинки, куда не заходит цитата. */
const TOP_PAD = 120
const FADE = 480

const LOGO_D = /\sd="([^"]+)"/.exec(logoRaw)?.[1] ?? ''
const LOGO_VIEW = (/viewBox="([^"]+)"/.exec(logoRaw)?.[1] ?? '0 0 24 24').split(/\s+/).map(Number)

type Ctx = OffscreenCanvasRenderingContext2D

const rgba = (c: RGB, a = 1) => `rgba(${c[0]}, ${c[1]}, ${c[2]}, ${a})`

/** Цвета карточки: тёмный фон, второй текст и ссылка — оттенок обложки, серая обложка даёт нейтральный тон. */
interface Tones {
  dark: RGB
  sub: RGB
  quiet: RGB
}

function tones(img: HTMLImageElement | null): Tones {
  let hue = 0
  let chroma = 0
  if (img) {
    const probe = new OffscreenCanvas(64, 64).getContext('2d', { willReadFrequently: true })
    if (probe) {
      probe.drawImage(img, 0, 0, 64, 64)
      const accent = pickAccent(probe.getImageData(0, 0, 64, 64).data)
      if (accent) ({ h: hue, c: chroma } = rgbToOklch(accent))
    }
  }
  return {
    dark: oklchToRgb({ l: 0.17, c: Math.min(chroma * 0.45, 0.045), h: hue }),
    sub: oklchToRgb({ l: 0.84, c: Math.min(chroma * 0.35, 0.05), h: hue }),
    quiet: oklchToRgb({ l: 0.7, c: Math.min(chroma * 0.3, 0.04), h: hue }),
  }
}

/** Обложка на всю область, лишнее по краям обрезано. */
function coverFill(g: Ctx, img: HTMLImageElement, x: number, y: number, w: number, h: number) {
  const k = Math.max(w / img.width, h / img.height)
  const dw = img.width * k
  const dh = img.height * k
  g.save()
  g.beginPath()
  g.rect(x, y, w, h)
  g.clip()
  g.drawImage(img, x + (w - dw) / 2, y + (h - dh) / 2, dw, dh)
  g.restore()
}

/** Обрезать по ширине с «…». */
function fit(g: Ctx, text: string, max: number): string {
  if (g.measureText(text).width <= max) return text
  const chars = cardCharacters(text)
  while (chars.length && g.measureText(chars.join('').trimEnd() + '…').width > max) chars.pop()
  return chars.join('').trimEnd() + '…'
}

function blockHeight(verses: string[][], size: number): number {
  const rows = verses.reduce((n, v) => n + v.length, 0)
  return rows * size * ROW_LINE + Math.max(0, verses.length - 1) * size * VERSE_GAP
}

function quote(g: Ctx, font: string, verses: string[][], size: number, top: number) {
  g.font = `${TEXT_WEIGHT} ${size}px ${font}`
  g.save()
  g.textBaseline = 'alphabetic'
  g.textAlign = 'left'
  g.fillStyle = '#fff'
  let y = top
  for (const verse of verses) {
    for (const row of verse) {
      y += size * ROW_LINE
      // базовая линия: середина строки минус пол-высоты знаков
      const first = row.match(/\p{Letter}/u)?.[0] ?? ''
      g.direction = /[\p{Script=Arabic}\p{Script=Hebrew}\p{Script=Syriac}\p{Script=Thaana}]/u.test(first) ? 'rtl' : 'ltr'
      g.fillText(row, PAD, y - (size * (ROW_LINE - 0.8)) / 2 - size * 0.02)
    }
    y += size * VERSE_GAP
  }
  g.restore()
}

/** Знак Sonar высотой `MARK`, правым краем в `right`, верхом в `y`. */
function mark(g: Ctx, right: number, y: number) {
  if (!LOGO_D) return
  const [vx = 0, vy = 0, vw = 24, vh = 24] = LOGO_VIEW
  const k = MARK / vh
  g.save()
  g.translate(right - vw * k, y)
  g.scale(k, k)
  g.translate(-vx, -vy)
  g.fillStyle = 'rgba(255, 255, 255, 0.9)'
  g.fill(new Path2D(LOGO_D), 'evenodd')
  g.restore()
}

function footer(g: Ctx, font: string, input: LyricCardInput, img: HTMLImageElement | null, t: Tones, w: number, h: number) {
  const top = h - FOOT_BOTTOM - FOOT_COVER
  g.save()
  g.beginPath()
  g.roundRect(PAD, top, FOOT_COVER, FOOT_COVER, 20)
  g.clip()
  if (img) g.drawImage(img, PAD, top, FOOT_COVER, FOOT_COVER)
  else {
    g.fillStyle = 'rgba(255, 255, 255, 0.12)'
    g.fillRect(PAD, top, FOOT_COVER, FOOT_COVER)
  }
  g.restore()

  const x = PAD + FOOT_COVER + 28
  const max = w - PAD - MARK - 40 - x
  g.textBaseline = 'alphabetic'
  g.fillStyle = '#fff'
  g.font = `700 38px ${font}`
  g.fillText(fit(g, input.title, max), x, top + 44)
  g.fillStyle = rgba(t.sub)
  g.font = `500 32px ${font}`
  g.fillText(fit(g, input.artist, max), x, top + 88)
  mark(g, w - PAD, top + (FOOT_COVER - MARK) / 2)

  if (input.link) {
    g.fillStyle = rgba(t.quiet, 0.8)
    g.font = `500 26px ${font}`
    g.fillText(input.link, PAD, h - 48)
  }
}

/** Нарисовать карточку и отдать PNG. */
export async function lyricCardPng(input: LyricCardInput): Promise<Blob> {
  const spec = LYRIC_CARD[input.format]
  const { width: w, height: h } = spec
  const font = fontFamily()
  await loadFonts(font)
  const img = input.cover ? await loadImage(input.cover) : null
  const canvas = new OffscreenCanvas(w, h)
  const g = canvas.getContext('2d')
  if (!g) throw new Error('Не удалось нарисовать картинку')

  const layout = layoutLyricCard(input.lines, input.format, (text, size) => {
    g.font = `${TEXT_WEIGHT} ${size}px ${font}`
    return g.measureText(text).width
  })
  const t = tones(img)
  g.fillStyle = rgba(t.dark)
  g.fillRect(0, 0, w, h)

  const footTop = h - FOOT_BOTTOM - FOOT_COVER
  const height = blockHeight(layout.verses, layout.size)
  // с обложкой цитата прижата к подвалу, обложка занимает верх; без неё — цитата по центру между краем и подвалом
  const bottomTop = footTop - QUOTE_FOOT_GAP - height
  if (img) {
    const cover = Math.min(Math.max(bottomTop + 140, h * 0.4), h * 0.75)
    coverFill(g, img, 0, 0, w, cover)
    const fade = g.createLinearGradient(0, cover - FADE, 0, cover - 1)
    // плавная ступень: без видимого шва, где обложка кончается
    for (let i = 0; i <= 8; i++) {
      const x = i / 8
      fade.addColorStop(x, rgba(t.dark, x * x * (3 - 2 * x)))
    }
    g.fillStyle = fade
    g.fillRect(0, cover - FADE, w, h - (cover - FADE))
    quote(g, font, layout.verses, layout.size, bottomTop)
  } else {
    quote(g, font, layout.verses, layout.size, Math.max(TOP_PAD, (footTop - height) / 2 - 40))
  }
  footer(g, font, input, img, t, w, h)
  return canvas.convertToBlob({ type: 'image/png' })
}

/** Имя файла: «Sonar - Исполнитель - Название» без запрещённых в Windows знаков. */
export function lyricCardName(artist: string, title: string): string {
  return `Sonar - ${artist} - ${title}`.replace(/[\\/:*?"<>|\u0000-\u001f]+/g, ' ').replace(/\s+/g, ' ').trim().slice(0, 120)
}
