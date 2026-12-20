// Режим клипа в полноэкранном плеере (docs/WINDOWS_CLIP_LYRICS_UI.md, P0): кадр 16:9 крупно по центру сверху,
// под ним строки песни, название с артистом, ползунок и нижняя панель. Высота кадра —
// min(85 % окна, окно − резерв, ширина × 9/16); резерв считается по измеренным высотам того, что под кадром.
// В тесном окне по очереди: сократить число строк → название и артист в одну строку → уменьшить кадр.
// Ничего не обрезается, не перекрывается и не прокручивается: сумма частей не больше высоты окна.

/** Доля окна, которую кадр может занять сверху. */
export const FRAME_SHARE = 0.85
/** Кадр ниже этой доли окна считается сжатым: сначала сокращаем число строк и уплотняем подписи. */
export const ROOM_SHARE = 0.65
export const PAD_X = 24
/** Отступ кадра от верха, когда чёлки окна не мешают. */
export const TOP_GAP = 12
export const GAP_LINES = 12
export const GAP_META = 10
export const GAP_SEEK = 6
export const GAP_FOOTER = 8
/** Между кадром и колонкой полного текста. */
export const GAP_SIDE = 32
/** Узкий кадр в виде «весь текст»: доля ширины под видео. */
export const SIDE_SHARE = 0.56

export type ClipRows = 0 | 1 | 2 | 3

export interface ClipLayoutInput {
  /** Внутренний размер окна в CSS-пикселях (на 125 % — уже поделённый на масштаб). */
  width: number
  height: number
  /** Нижняя панель кнопок (измеряется). */
  footer: number
  /** Чёлки по углам: ширина самой широкой и высота (измеряются). Кадр под них не заходит. */
  notchW: number
  notchH: number
  /** Высоты текущей и соседних (приглушённых) строк; 0 — слов нет или выбран вид «без слов». */
  lineCurrent: number
  lineNext: number
  /** Название и артист: двумя строками и одной строкой. */
  metaFull: number
  metaCompact: number
  /** Ползунок со временем. */
  seek: number
  /** «Весь текст»: кадр слева, колонка текста справа. */
  idle?: boolean
  side?: boolean
}

export interface ClipLayout {
  frameW: number
  frameH: number
  /** Отступ кадра сверху. */
  top: number
  /** Сколько строк песни под кадром, от предыдущей/текущей/следующей до режима без слов. */
  rows: ClipRows
  /** Название и артист — одной строкой. */
  compact: boolean
  /** Высота поля строк под кадром. */
  linesH: number
  /** Ширина колонки полного текста (только `side`). */
  textW: number
  /** Сколько всего занято по высоте — для проверки, что всё влезло. */
  used: number
}

/** Высота кадра по формуле спеки: min(0,85·H, H − резерв, доступная ширина · 9/16), не меньше нуля. */
export function frameHeight(height: number, reserve: number, availW: number): number {
  return Math.max(0, Math.floor(Math.min(FRAME_SHARE * height, height - reserve, (availW * 9) / 16)))
}

interface Level { rows: ClipRows; compact: boolean }

export function clipLayout(i: ClipLayoutInput): ClipLayout {
  const H = Math.max(0, i.height)
  const availW = Math.max(0, i.width - 2 * PAD_X)
  const words = i.lineCurrent > 0 && !i.side
  const levels: Level[] = words
    ? [{ rows: 3, compact: false }, { rows: 2, compact: false }, { rows: 1, compact: false }, { rows: 1, compact: true }, { rows: 0, compact: true }]
    : [{ rows: 0, compact: false }, { rows: 0, compact: true }]

  const linesH = (rows: ClipRows) => rows === 3 ? i.lineCurrent + i.lineNext * 2 : rows * i.lineCurrent
  const below = (l: Level) =>
    (l.rows ? GAP_LINES + linesH(l.rows) : 0) + GAP_META + (l.compact ? i.metaCompact : i.metaFull) + (i.idle ? 12 : GAP_SEEK + i.seek + GAP_FOOTER + i.footer)

  const place = (l: Level) => {
    const frameW0 = i.side ? Math.max(0, Math.floor((availW - GAP_SIDE) * SIDE_SHARE)) : availW
    const fit = (top: number) => frameHeight(H, top + below(l), frameW0)
    let top = TOP_GAP
    let h = fit(top)
    // кадр не должен заходить под чёлки: либо он чуть уже и встаёт между ними, либо начинается ниже них —
    // берётся тот вариант, где кадр крупнее
    const left = i.side ? PAD_X : (i.width - (h * 16) / 9) / 2
    const right = i.side ? i.width - PAD_X - (h * 16) / 9 : left
    if (Math.min(left, right) < i.notchW + 8) {
      const lower = Math.max(TOP_GAP, i.notchH + 8)
      const dropped = fit(lower)
      const between = i.side ? 0 : frameHeight(H, top + below(l), Math.max(0, i.width - 2 * (i.notchW + 8)))
      if (between >= dropped) h = between
      else { top = lower; h = dropped }
    }
    const w = Math.floor((h * 16) / 9)
    return { h, w, top, used: top + h + below(l) }
  }

  const ideal = Math.floor(Math.min(FRAME_SHARE * H, ((i.side ? Math.floor((availW - GAP_SIDE) * SIDE_SHARE) : availW) * 9) / 16))
  let pick = levels[levels.length - 1]
  let at = place(pick)
  for (const l of levels) {
    const p = place(l)
    // кадр упёрся в ширину или почти в свой потолок — убирать строки незачем; иначе — пока не станет просторно
    if (p.h >= ideal - 1 || p.h >= ROOM_SHARE * H) { pick = l; at = p; break }
  }
  const textW = i.side ? Math.max(0, availW - at.w - GAP_SIDE) : 0
  return { frameW: at.w, frameH: at.h, top: at.top, rows: pick.rows, compact: pick.compact, linesH: linesH(pick.rows), textW, used: at.used }
}
