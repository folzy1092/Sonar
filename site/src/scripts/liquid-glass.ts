// «Жидкое стекло»: края элемента преломляют фон под ним, середина почти чистая.
// Работает через `backdrop-filter: url(#lg-N)` — SVG-фильтр с картой смещения (feImage + feDisplacementMap).
// Карту рисуем на <canvas> под размер и скругление элемента, поэтому в репо картинок нет.
// url() внутри backdrop-filter понимает только Chromium; в Safari и Firefox такая декларация станет невалидной
// целиком, поэтому там ничего не ставим — остаётся запасной вариант из global.css (`.glass`: blur + saturate).
// Какие элементы берём: `[data-glass]` и `.btn--ghost`.

const SELECTOR = '[data-glass], .btn--ghost'
const SVG_NS = 'http://www.w3.org/2000/svg'
const FILTER_TAIL = 'saturate(1.6) brightness(1.02)'
const BLUR = '1.5px'
/** Ширина «линзы» у края (px). Дальше от края карта нейтральная — смещения нет. */
const BEZEL_MAX = 18
/** Потолок пикселей карты: большие панели рисуем уменьшенными, SVG растянет. */
const MAX_MAP_PIXELS = 160_000
const REGEN_DELAY_MS = 120
/** Во сколько раз максимальное смещение пикселя больше ширины линзы (feDisplacementMap смещает на scale/2). */
const SCALE_PER_BEZEL = 1.6

export interface DisplacementMap {
  width: number
  height: number
  /** RGBA, по 4 байта на пиксель; R и G — смещение по x и y (128 = нет смещения), B = 128, A = 255. */
  data: Uint8ClampedArray<ArrayBuffer>
}

/** Сила смещения на глубине `t` от края линзы (0 — на самом краю, 1 — граница линзы). */
export function bezelStrength(t: number): number {
  if (t >= 1) return 0
  if (t <= 0) return 1
  return Math.pow(1 - t, 2.2)
}

/**
 * Карта смещения для скруглённого прямоугольника `width × height` с радиусом `radius` (все в пикселях карты).
 * Внутри линзы шириной `bezel` пиксель смещается к центру по нормали к краю; остальное — нейтральное.
 */
export function buildDisplacementMap(width: number, height: number, radius: number, bezel: number): DisplacementMap {
  const w = Math.max(1, Math.round(width))
  const h = Math.max(1, Math.round(height))
  const data = new Uint8ClampedArray(w * h * 4)
  const hw = w / 2
  const hh = h / 2
  const r = Math.max(0, Math.min(radius, hw, hh))
  for (let y = 0; y < h; y++) {
    for (let x = 0; x < w; x++) {
      const dx = x + 0.5 - hw
      const dy = y + 0.5 - hh
      const qx = Math.abs(dx) - (hw - r)
      const qy = Math.abs(dy) - (hh - r)
      // нормаль наружу (nx, ny) и расстояние от края внутрь
      let nx: number
      let ny: number
      let depth: number
      if (qx > 0 && qy > 0) {
        const len = Math.hypot(qx, qy)
        nx = (qx / len) * Math.sign(dx)
        ny = (qy / len) * Math.sign(dy)
        depth = r - len
      } else if (qx > qy) {
        nx = Math.sign(dx)
        ny = 0
        depth = r - qx
      } else {
        nx = 0
        ny = Math.sign(dy)
        depth = r - qy
      }
      const strength = bezel > 0 ? bezelStrength(depth / bezel) : 0
      const i = (y * w + x) * 4
      // внутрь = против нормали
      data[i] = 128 - nx * strength * 127
      data[i + 1] = 128 - ny * strength * 127
      data[i + 2] = 128
      data[i + 3] = 255
    }
  }
  return { width: w, height: h, data }
}

interface UserAgentDataNavigator extends Navigator {
  userAgentData?: unknown
}

/** Chromium (Chrome, Edge, Opera, Яндекс…) — единственные, кто принимает url() в backdrop-filter. */
export function supportsBackdropUrl(nav: UserAgentDataNavigator = navigator): boolean {
  if (nav.userAgentData !== undefined) return true
  const ua = nav.userAgent
  // на iOS любой браузер — это WebKit (CriOS, EdgiOS, FxiOS), он url() не понимает
  return /Chrome|Chromium|Edg\//.test(ua) && !/Firefox|FxiOS|CriOS|EdgiOS|OPiOS/.test(ua)
}

/** Радиус скругления из computed style: `12px`, `999px` или проценты — в пикселях, не больше половины меньшей стороны. */
export function resolveRadius(css: string, width: number, height: number): number {
  const half = Math.min(width, height) / 2
  const value = parseFloat(css)
  if (!Number.isFinite(value)) return 0
  const px = css.trim().endsWith('%') ? (value / 100) * Math.min(width, height) : value
  return Math.max(0, Math.min(px, half))
}

interface Entry {
  filter: SVGFilterElement
  image: SVGFEImageElement
  displace: SVGFEDisplacementMapElement
  timer: number | undefined
  key: string
}

let started = false
let counter = 0
let svgRoot: SVGSVGElement | null = null
const entries = new Map<HTMLElement, Entry>()
const mapCache = new Map<string, string>()
let resizeObserver: ResizeObserver | null = null
let scanQueued = false

function root(): SVGSVGElement {
  if (svgRoot) return svgRoot
  const svg = document.createElementNS(SVG_NS, 'svg')
  svg.setAttribute('width', '0')
  svg.setAttribute('height', '0')
  svg.setAttribute('aria-hidden', 'true')
  svg.style.cssText = 'position:absolute;width:0;height:0;pointer-events:none'
  document.body.appendChild(svg)
  svgRoot = svg
  return svg
}

function mapDataUrl(w: number, h: number, radius: number, bezel: number): string {
  const key = `${w}x${h}r${radius}b${bezel}`
  const cached = mapCache.get(key)
  if (cached) return cached
  // карта меньше элемента, если он большой: все размеры в ней домножаем на k
  const k = Math.min(1, Math.sqrt(MAX_MAP_PIXELS / (w * h)))
  const map = buildDisplacementMap(w * k, h * k, radius * k, bezel * k)
  const canvas = document.createElement('canvas')
  canvas.width = map.width
  canvas.height = map.height
  const ctx = canvas.getContext('2d')
  if (!ctx) return ''
  ctx.putImageData(new ImageData(map.data, map.width, map.height), 0, 0)
  const url = canvas.toDataURL('image/png')
  if (mapCache.size > 40) mapCache.clear()
  mapCache.set(key, url)
  return url
}

function setBackdrop(el: HTMLElement, value: string | null): void {
  for (const prop of ['backdrop-filter', '-webkit-backdrop-filter']) {
    if (value === null) el.style.removeProperty(prop)
    else el.style.setProperty(prop, value)
  }
}

function createEntry(el: HTMLElement): Entry {
  const id = `lg-${++counter}`
  const filter = document.createElementNS(SVG_NS, 'filter')
  filter.setAttribute('id', id)
  filter.setAttribute('filterUnits', 'userSpaceOnUse')
  filter.setAttribute('primitiveUnits', 'userSpaceOnUse')
  filter.setAttribute('color-interpolation-filters', 'sRGB')
  filter.setAttribute('x', '0')
  filter.setAttribute('y', '0')
  const image = document.createElementNS(SVG_NS, 'feImage')
  image.setAttribute('x', '0')
  image.setAttribute('y', '0')
  image.setAttribute('preserveAspectRatio', 'none')
  image.setAttribute('result', 'map')
  const displace = document.createElementNS(SVG_NS, 'feDisplacementMap')
  displace.setAttribute('in', 'SourceGraphic')
  displace.setAttribute('in2', 'map')
  displace.setAttribute('xChannelSelector', 'R')
  displace.setAttribute('yChannelSelector', 'G')
  filter.append(image, displace)
  root().appendChild(filter)
  setBackdrop(el, `blur(${BLUR}) url(#${id}) ${FILTER_TAIL}`)
  return { filter, image, displace, timer: undefined, key: '' }
}

function dropEntry(el: HTMLElement, entry: Entry): void {
  window.clearTimeout(entry.timer)
  entry.filter.remove()
  resizeObserver?.unobserve(el)
  entries.delete(el)
}

/** Размер и карта смещения под текущий вид элемента. Размеры меняем сразу, карту перерисовываем с задержкой. */
function update(el: HTMLElement, entry: Entry, immediate: boolean): void {
  const w = el.offsetWidth
  const h = el.offsetHeight
  if (w < 2 || h < 2) {
    // элемент скрыт: стекло вернётся, когда у него появится размер
    setBackdrop(el, null)
    entry.key = ''
    return
  }
  const id = entry.filter.id
  setBackdrop(el, `blur(${BLUR}) url(#${id}) ${FILTER_TAIL}`)
  const radius = resolveRadius(getComputedStyle(el).borderTopLeftRadius, w, h)
  const bezel = Math.min(BEZEL_MAX, Math.min(w, h) / 2)
  entry.filter.setAttribute('width', String(w))
  entry.filter.setAttribute('height', String(h))
  entry.image.setAttribute('width', String(w))
  entry.image.setAttribute('height', String(h))
  entry.displace.setAttribute('scale', String(Math.round(bezel * SCALE_PER_BEZEL * 10) / 10))
  const key = `${w}x${h}r${radius}`
  if (key === entry.key) return
  const regen = () => {
    const url = mapDataUrl(w, h, radius, bezel)
    if (url) entry.image.setAttribute('href', url)
    entry.key = key
  }
  window.clearTimeout(entry.timer)
  if (immediate || entry.key === '') regen()
  else entry.timer = window.setTimeout(regen, REGEN_DELAY_MS)
}

function scan(): void {
  scanQueued = false
  for (const [el, entry] of entries) {
    if (!el.isConnected) dropEntry(el, entry)
  }
  for (const el of document.querySelectorAll<HTMLElement>(SELECTOR)) {
    if (entries.has(el)) continue
    const entry = createEntry(el)
    entries.set(el, entry)
    resizeObserver?.observe(el)
    update(el, entry, true)
  }
}

/** Есть ли среди добавленных или удалённых узлов элементы: правки текста и комментарии сканирования не требуют. */
export function hasElementChanges(records: ReadonlyArray<Pick<MutationRecord, 'addedNodes' | 'removedNodes'>>): boolean {
  for (const record of records) {
    for (const list of [record.addedNodes, record.removedNodes]) {
      for (const node of Array.from(list)) {
        if (node.nodeType === 1) return true
      }
    }
  }
  return false
}

function queueScan(): void {
  if (scanQueued) return
  scanQueued = true
  requestAnimationFrame(scan)
}

/** Включает стекло на `[data-glass]` и `.btn--ghost`; новые элементы подхватывает сам. В не-Chromium ничего не делает. */
export function initLiquidGlass(): void {
  if (started || typeof document === 'undefined') return
  if (!supportsBackdropUrl()) return
  started = true
  resizeObserver = new ResizeObserver((list) => {
    for (const item of list) {
      const el = item.target as HTMLElement
      const entry = entries.get(el)
      if (entry) update(el, entry, false)
    }
  })
  // только childList: текст (characterData) и атрибуты не слушаем; дальше отсеиваем записи без элементов
  new MutationObserver((records) => {
    if (hasElementChanges(records)) queueScan()
  }).observe(document.body, { childList: true, subtree: true })
  scan()
}
