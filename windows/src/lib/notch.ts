// «Чёлка» с кнопками окна, как у Dotify (chrome-notch): из правого верхнего угла карточки маской
// вырезается островок размером с блок кнопок, в вырезе виден фон окна. Внутренний угол выреза
// скруглён, нижний край переходит в правый край карточки выпуклым углом — радиусы как у Dotify.
// Сам островок лежит вне карточки (иначе маска срежет и его), карточка только освобождает место.

/** Путь выреза для угла w×h (Dotify: радиусы не больше 14 px). Экспорт — для тестов. */
export function notchPath(notchW: number, notchH: number, cardRadius: number) {
  const s = Math.min(14, notchW / 2, notchH / 2)
  const r = Math.min(Math.max(cardRadius, s), 14)
  const w = notchW + s
  const h = notchH + r
  const f = (n: number) => n.toFixed(1)
  const arc = (rad: number, sweep: 0 | 1, x: number, y: number) => `A${f(rad)},${f(rad)} 0 0 ${sweep} ${f(x)},${f(y)}`
  const d = [
    'M0,0',
    arc(s, 1, s, s),
    `V${f(notchH - s)}`,
    arc(s, 0, 2 * s, notchH),
    `H${f(w - r)}`,
    arc(r, 1, w, notchH + r),
    `V${f(h)}`,
    'H0',
    'Z',
  ].join(' ')
  return { w, h, d }
}

/** Маска карточки: угол — SVG с вырезом, остальное — две сплошные полосы (слева и снизу). */
function apply(card: HTMLElement, island: HTMLElement) {
  const n = Math.ceil(island.offsetWidth)
  const a = Math.ceil(island.offsetHeight)
  if (!n || !a) return clear(card)
  const radius = parseFloat(getComputedStyle(card).borderTopRightRadius) || 0
  const { w, h, d } = notchPath(n, a, radius)
  const svg = `<svg xmlns='http://www.w3.org/2000/svg' width='${w}' height='${h}' viewBox='0 0 ${w} ${h}'><path d='${d}' fill='white'/></svg>`
  const image = `url("data:image/svg+xml,${encodeURIComponent(svg)}"), linear-gradient(#000, #000), linear-gradient(#000, #000)`
  const size = `${w}px ${h}px, calc(100% - ${w}px) 100%, 100% calc(100% - ${h}px)`
  const st = card.style
  st.maskImage = st.webkitMaskImage = image
  st.maskSize = st.webkitMaskSize = size
  st.maskPosition = st.webkitMaskPosition = 'right top, left top, left bottom'
  st.maskRepeat = st.webkitMaskRepeat = 'no-repeat'
  st.setProperty('--notch-w', `${n}px`)
  st.setProperty('--notch-h', `${a}px`)
}

function clear(card: HTMLElement) {
  const st = card.style
  for (const p of ['mask-image', '-webkit-mask-image', 'mask-size', '-webkit-mask-size', 'mask-position', '-webkit-mask-position', 'mask-repeat', '-webkit-mask-repeat', '--notch-w', '--notch-h'])
    st.removeProperty(p)
}

// ---- «Чёлка» по центру сверху (tabs.style = notch, COMMUNITY Э2) ----
// Выемка в верхнем крае карточки по центру: стенки уходят вниз, нижние углы скруглены (`r`), верхние — «вливаются» в
// край карточки обратным скруглением (`s`). Здесь путь — то, что ВЫРЕЗАЕТСЯ (рисуем непрозрачным), а маска карточки —
// «всё минус вырезы» (`mask-composite: subtract`), так в одной маске уживаются выемка и угол под кнопки окна.

/** Вырез выемки шириной `notchW` (по низу) и глубиной `notchH`. Ширина рисунка — `notchW + 2s`. Экспорт — для тестов. */
export function centerCutPath(notchW: number, notchH: number) {
  const s = Math.min(12, notchH / 2)
  const r = Math.min(14, notchW / 4, notchH / 2)
  const w = notchW + 2 * s
  const f = (n: number) => n.toFixed(1)
  const arc = (rad: number, sweep: 0 | 1, x: number, y: number) => `A${f(rad)},${f(rad)} 0 0 ${sweep} ${f(x)},${f(y)}`
  const d = [
    'M0,0',
    arc(s, 1, s, s),
    `V${f(notchH - r)}`,
    arc(r, 0, s + r, notchH),
    `H${f(s + notchW - r)}`,
    arc(r, 0, s + notchW, notchH - r),
    `V${f(s)}`,
    arc(s, 1, w, 0),
    'Z',
  ].join(' ')
  return { w, h: notchH, d }
}

const svgUrl = (w: number, h: number, body: string) =>
  `url("data:image/svg+xml,${encodeURIComponent(`<svg xmlns='http://www.w3.org/2000/svg' width='${w}' height='${h}' viewBox='0 0 ${w} ${h}'>${body}</svg>`)}")`

/** Вырез угла под островок кнопок: прямоугольник угла минус форма карточки из `notchPath` (evenodd). */
function cornerCut(n: number, a: number, radius: number) {
  const { w, h, d } = notchPath(n, a, radius)
  return { w, h, url: svgUrl(w, h, `<path fill-rule='evenodd' d='M0,0 H${w} V${h} H0 Z ${d}' fill='white'/>`) }
}

/** Шаг ширины выемки: подпись активной вкладки раскрывается плавно, и без шага маска (новая SVG-картинка) собиралась бы
 *  на каждом кадре — лишняя перерисовка всей карточки и мигание выемки, пока WebView грузит картинку маски. */
export const NOTCH_STEP = 8
export const stepUp = (n: number, step = NOTCH_STEP) => Math.ceil(n / step) * step

function applyBoth(card: HTMLElement, center: HTMLElement, corner: HTMLElement | undefined) {
  const cw = stepUp(center.offsetWidth)
  const ch = Math.ceil(center.offsetHeight)
  if (!cw || !ch) return clearAll(card)
  const kw = corner ? Math.ceil(corner.offsetWidth) : 0
  const kh = corner ? Math.ceil(corner.offsetHeight) : 0
  const key = `${cw}x${ch}|${kw}x${kh}|${card.offsetWidth}`
  if (card.dataset.cut === key) return
  card.dataset.cut = key
  const c = centerCutPath(cw, ch)
  const layers = ['linear-gradient(#000, #000)', svgUrl(c.w, c.h, `<path d='${c.d}' fill='white'/>`)]
  const sizes = ['100% 100%', `${c.w}px ${c.h}px`]
  const places = ['left top', 'center top']
  if (corner?.offsetWidth) {
    const radius = parseFloat(getComputedStyle(card).borderTopRightRadius) || 0
    const k = cornerCut(Math.ceil(corner.offsetWidth), Math.ceil(corner.offsetHeight), radius)
    layers.push(k.url)
    sizes.push(`${k.w}px ${k.h}px`)
    places.push('right top')
    card.style.setProperty('--notch-h', `${Math.ceil(corner.offsetHeight)}px`)
  }
  const st = card.style
  st.maskImage = st.webkitMaskImage = layers.join(', ')
  st.maskSize = st.webkitMaskSize = sizes.join(', ')
  st.maskPosition = st.webkitMaskPosition = places.join(', ')
  st.maskRepeat = st.webkitMaskRepeat = 'no-repeat'
  // верхний слой «всё» минус объединение вырезов под ним
  st.setProperty('mask-composite', ['subtract', ...layers.slice(1).map(() => 'add')].join(', '))
  st.setProperty('-webkit-mask-composite', ['source-out', ...layers.slice(1).map(() => 'source-over')].join(', '))
  st.setProperty('--center-notch-h', `${ch}px`)
}

function clearAll(card: HTMLElement) {
  delete card.dataset.cut
  clear(card)
  for (const p of ['mask-composite', '-webkit-mask-composite', '--center-notch-h']) card.style.removeProperty(p)
}

/** Одна маска карточки на любой стиль (App.svelte): `center` — выемка «Чёлки» (с углом под кнопки, если есть
 *  `corner`), без неё — только угол (`notch`), без обоих — ничего. Два отдельных действия на одной карточке стирали
 *  бы маску друг друга. */
export function cardCut(card: HTMLElement, els: { center?: HTMLElement; corner?: HTMLElement }) {
  let raf = 0
  let cur = els
  const draw = () => {
    if (cur.center) applyBoth(card, cur.center, cur.corner)
    else if (cur.corner) {
      clearAll(card)
      apply(card, cur.corner)
    } else clearAll(card)
  }
  const ro = new ResizeObserver(() => {
    if (raf) return
    raf = requestAnimationFrame(() => {
      raf = 0
      draw()
    })
  })
  const watch = (next: { center?: HTMLElement; corner?: HTMLElement }) => {
    ro.disconnect()
    cur = next
    for (const el of [next.center, next.corner]) if (el) ro.observe(el)
    if (next.center || next.corner) ro.observe(card)
    draw()
  }
  watch(els)
  return {
    update: watch,
    destroy() {
      ro.disconnect()
      cancelAnimationFrame(raf)
      clearAll(card)
    },
  }
}
