import { setLibraryDensity } from './library-density'
import { surfaceMaterial, surfaceOpacity } from './player-material'
// Тема под обложку (SPEC §4.4, `appearance.cover_theme`): цвет текущей обложки → акцент, фон и
// текст на акценте. Обложка идёт через локальный `/cover` (CORS и кэш на диске), цвета меняются
// плавно (CSS @property в tokens.css). Выключено — готовая тема (`appearance.preset`), обложка
// серая — монохромная.
import { api } from '../lib/api'
import { isTauri } from '../lib/tauri'
import { offline } from '../lib/offline.svelte'
import { player } from '../player/player.svelte'
import { COVER_STRENGTH, coverPalette, DECOR_VARS, oklch, type CoverInfo, themeFrom, TINTS, type CoverStrength, type RGB, type Surface, type Tint } from './palette'
import { settings } from '../lib/settings.svelte'
import { cacheAdmissionLimit } from '../lib/access'
import { mySubscription, testFreeOn } from '../lib/my-subscription.svelte'
import { titlebarSwitchTarget } from '../lib/settings-migrate'
import { setAnimations } from '../lib/motion'
import { CUSTOM_PREFIX, fontStack, RADII, WIDE_FONTS } from './look'
import { AXES, axisKey, CUSTOM_STYLE_PREFIX, DISPLAY_TUNING, matchStyle, newCustom, styleAxes, WDTH_FONTS, type StyleAxes } from './style'
import { loadCustomFont } from './custom-font'

let port: number | null = null
let portAsk: Promise<number> | null = null
let cachePolicy: Promise<void> = Promise.resolve()

const SURFACE_IDS = { classic: 1, echo: 1, signal: 1, edge: 1, tactile: 1, monolith: 1 }

/** Адрес обложки через локальный сервер (для canvas нужен CORS). */
export async function proxied(url: string): Promise<string> {
  if (!isTauri) return url
  // один запрос порта на всех: при запуске обложек десятки, и каждая спрашивала бы порт сама
  portAsk ??= api.streamPort().catch((error) => {
    portAsk = null
    throw error
  })
  port ??= await portAsk
  return `http://127.0.0.1:${port}/cover?u=${encodeURIComponent(url)}`
}

export type { CoverInfo } from './palette'

const cache = new Map<string, CoverInfo>()
const latestSample = new Map<string, Promise<CoverInfo | null>>()
const CACHE_MAX = 300
const SAMPLE = 64

/**
 * Откуда брать цвет (PACK_1 §7а). Корень «тема ~10 с на прошлом треке»: тема качала обложку **второй раз** — через
 * локальный `/cover` и Rust-клиент (`net.rs`, `connect_timeout` = 10 с), хотя WebView уже показал ту же картинку в
 * мини-плеере (`offline.src(cover_url)`). Подвисло соединение Rust-клиента к CDN — тема ждала ровно 10 с, получала 502 и
 * уходила в серую. Теперь сначала — та же картинка, что показана (в сети — прямо с CDN, она уже в кэше WebView; CDN
 * сервисов отдают `Access-Control-Allow-Origin: *`), и только если её не прочитать — через `/cover`.
 */
export function colorSources(shown: string | undefined, proxy: string | undefined): string[] {
  if (!proxy) return shown ? [shown] : []
  return shown && shown !== proxy ? [shown, proxy] : [proxy]
}

/** Пробы 64×64 картинки → цвет; не загрузилась или холст «испорчен» (нет CORS) — undefined (пробуем следующий адрес). */
function sample(src: string): Promise<CoverInfo | undefined> {
  return new Promise((resolve) => {
    const img = new Image()
    img.crossOrigin = 'anonymous'
    img.decoding = 'async'
    img.onload = () => {
      try {
        const c = document.createElement('canvas')
        c.width = c.height = SAMPLE
        const g = c.getContext('2d', { willReadFrequently: true })!
        g.drawImage(img, 0, 0, SAMPLE, SAMPLE)
        const px = g.getImageData(0, 0, SAMPLE, SAMPLE).data
        resolve(coverPalette(px) ?? undefined)
      } catch {
        resolve(undefined)
      }
    }
    img.onerror = () => resolve(undefined)
    img.src = src
  })
}

/** Акцент и светлота картинки (кэш в памяти); не загрузилась ни так, ни через `/cover` — null. */
export async function coverInfo(url: string): Promise<CoverInfo | null> {
  if (cache.has(url)) return cache.get(url)!
  // При возврате к тому же URL старая загрузка может завершиться последней.
  const request = readCover(url)
  latestSample.set(url, request)
  try {
    const info = await request
    if (latestSample.get(url) !== request) return cache.get(url) ?? info
    // Ошибку не запоминаем: при следующем обращении сеть или локальный кэш могут появиться.
    if (!info) return null
    if (cache.size >= CACHE_MAX) cache.clear()
    cache.set(url, info)
    return info
  } finally {
    if (latestSample.get(url) === request) latestSample.delete(url)
  }
}

async function readCover(url: string): Promise<CoverInfo | null> {
  const proxy = isTauri ? await proxied(url).catch(() => undefined) : undefined
  const shown = offline.src(url)
  let info: CoverInfo | null = null
  for (const src of colorSources(shown, proxy)) {
    const got = await sample(src)
    if (got) {
      info = got
      break
    }
  }
  // запрос через локальный `/cover` кладёт обложку в кэш на диске: в офлайне списки, мини-плеер и тема берут её оттуда.
  // Цвет его больше не ждёт — греем кэш в фоне
  if (proxy && shown !== proxy) {
    const warm = new Image()
    warm.src = proxy
  }
  return info
}

/** Сколько ждать цвет новой обложки, прежде чем уйти в нейтральную. */
const NEUTRAL_AFTER_MS = 180

/** Цвет этой обложки ещё не считали (PACK_1 §7а): тема сразу уходит в нейтральную, а не держит цвет прошлого трека,
 *  пока картинка качается и считается. */
export function coverPending(cover: boolean, url: string | null, known: (u: string) => boolean = (u) => cache.has(u)): boolean {
  return cover && !!url && !known(url)
}

/** Дождаться цвета новой обложки, но не дольше `wait`: `stale` — за это время трек сменился ещё раз (эту тему уже
 *  не применять), `ready` — цвет посчитан, `neutral` — не успели, пока нейтральная. */
export async function settleCover(
  url: string,
  ticket: number,
  current: () => number,
  load: (u: string) => Promise<unknown>,
  wait = NEUTRAL_AFTER_MS,
): Promise<'stale' | 'ready' | 'neutral'> {
  const ready = await Promise.race([
    load(url).then(
      () => true,
      () => true,
    ),
    new Promise<boolean>((r) => setTimeout(() => r(false), wait)),
  ])
  if (ticket !== current()) return 'stale'
  return ready ? 'ready' : 'neutral'
}

/** Акцентный цвет картинки (кэш в памяти). */
export async function colorOf(url: string): Promise<RGB | null> {
  return (await coverInfo(url))?.accent ?? null
}

/** Готовые темы (`appearance.preset`, pc/Screenshot_1): акцент; фон — его оттенок. */
export const PRESETS: { id: string; title: string; accent: RGB | null; black?: boolean }[] = [
  { id: 'neutral', title: 'Neutral', accent: null },
  { id: 'amoled', title: 'AMOLED', accent: null, black: true },
  { id: 'crimson', title: 'Crimson', accent: [229, 72, 77] },
  { id: 'nord', title: 'Nord', accent: [136, 192, 208] },
  { id: 'sky', title: 'Sky', accent: [76, 154, 255] },
  { id: 'mint', title: 'Mint', accent: [62, 207, 142] },
  { id: 'violet', title: 'Violet', accent: [169, 112, 255] },
  { id: 'blossom', title: 'Blossom', accent: [240, 84, 122] },
  { id: 'sakura', title: 'Sakura', accent: [244, 166, 196] },
  { id: 'terminal', title: 'Terminal', accent: [34, 229, 90] },
  { id: 'aqua', title: 'Aqua', accent: [46, 196, 182] },
  { id: 'sunset', title: 'Sunset', accent: [255, 138, 61] },
  { id: 'slate', title: 'Slate', accent: [107, 140, 255] },
]

interface ApplyInput {
  cover: boolean
  url: string | null
  preset: string
  surface: Surface
  light: boolean
  /** Альфа фона и поверхностей при прозрачности окна (1 — непрозрачно). */
  glass: number
  strength: CoverStrength
  tint: Tint
}

class Theme {
  /** Цвет текущей обложки (для образца «Под трек» в настройках). */
  accent = $state<RGB | null>(null)
  private started = false

  get enabled() {
    return settings.get('appearance.cover_theme')
  }

  init() {
    if (this.started) return
    this.started = true
    if (typeof matchMedia === 'function') {
      const mq = matchMedia('(prefers-color-scheme: light)')
      mq.addEventListener('change', (e) => (this.systemLight = e.matches))
    }
    void settings.load().then(() => {
      this.switchToClassic()
      this.switchToSonarRail()
      this.switchToTitlebar()
    })
    $effect.root(() => {
      $effect(() => {
        const on = settings.get('appearance.cover_theme')
        const preset = settings.get('appearance.preset')
        const surface = settings.get('appearance.surface')
        const light = this.light
        const glass = settings.get('appearance.glass') ? Math.max(0.15, Math.min(1, settings.get('appearance.opacity') / 100)) : 1
        const url = on ? (player.current?.cover_url ?? null) : null
        const strength = settings.get('appearance.cover_strength')
        const tint = settings.get('appearance.tint')
        void this.apply({ cover: on, url, preset, surface, light, glass, strength, tint })
      })
      $effect(() => {
        setAnimations(settings.get('appearance.animations'))
      })
      // шрифты (Интерфейс → Стиль): интерфейса — `appearance.font`, заголовков (Sonar Mix,
      // названия страниц и разделов) — `appearance.font_display` со своей шириной, жирностью и
      // трекингом (style.ts DISPLAY_TUNING). Заголовков нет — те же, что у интерфейса.
      $effect(() => {
        const name = settings.get('appearance.font')
        const display = settings.get('appearance.font_display')
        if (name.startsWith(CUSTOM_PREFIX) || display.startsWith(CUSTOM_PREFIX)) void loadCustomFont()
        const root = document.documentElement
        const st = root.style
        const f = fontStack(name)
        const d = fontStack(display) ?? f
        root.classList.toggle('custom-font', !!f)
        root.classList.toggle('display-font', !!d)
        root.classList.toggle('display-wide', WIDE_FONTS.has(display))
        // у шрифта заголовков есть ось ширины — заголовок «дышит» при смене трека (стиль «Эхо»)
        root.classList.toggle('display-wdth', WDTH_FONTS.has(display))
        const set = (k: string, v: string | null | undefined) => (v ? st.setProperty(k, v) : st.removeProperty(k))
        set('--font', f)
        set('--font-display', d)
        set('--font-wave', d)
        const tune = DISPLAY_TUNING[display] ?? {}
        set('--display-wdth', tune.wdth ? String(tune.wdth) : null)
        set('--display-weight', tune.weight ? String(tune.weight) : null)
        set('--display-tracking', tune.tracking)
      })
      // Player chrome is scoped to its own surfaces, never toggles the native window's Mica.
      $effect(() => {
        const root = document.documentElement
        root.dataset.playerMaterial = surfaceMaterial(settings.get('player.surface_material'))
        root.style.setProperty('--player-surface-opacity', `${surfaceOpacity(settings.get('player.surface_opacity'))}%`)
      })
      // прозрачность окна: системный эффект под окном (Mica / Blur, glass.rs)
      $effect(() => {
        const on = settings.get('appearance.glass')
        const root = document.documentElement
        root.classList.toggle('glass', on)
        if (isTauri) void api.setGlass(on).catch(() => {})
      })
      // Композиция не меняет цвет, материал, масштаб шрифта и раскладку кнопок.
      $effect(() => {
        document.documentElement.toggleAttribute('data-studio-layout', settings.get('appearance.studio_layout') === true)
      })
      $effect(() => setLibraryDensity(document.documentElement, settings.get('appearance.library_density')))
      // язык документа — для переносов, чтения с экрана и шрифтов
      $effect(() => {
        document.documentElement.lang = settings.get('general.language')
      })
      // кэш треков на диске (Система → Хранилище) — настройки уходят в Rust при запуске и при смене
      $effect(() => {
        const on = settings.get('storage.cache_tracks')
        const limit = settings.get('storage.cache_limit_mb')
        const admission = cacheAdmissionLimit(mySubscription(), testFreeOn())
        if (isTauri) cachePolicy = cachePolicy.then(() => api.setTrackCache(on, limit, admission)).catch(() => {})
      })
      // толщина линий иконок и как отмечен выбранный раздел левой панели (Интерфейс → Стиль)
      $effect(() => {
        const root = document.documentElement
        root.style.setProperty('--icon-stroke', String(settings.get('appearance.icon_stroke') || 2))
        root.dataset.nav = settings.get('appearance.anim_nav')
      })
      // оформление заголовков: как есть или «журнальное» (капсом, крупно, номера разделов)
      $effect(() => {
        document.documentElement.classList.toggle('title-editorial', settings.get('appearance.title_style') === 'editorial')
      })
      // размер и жирность текста (Интерфейс → Вид)
      $effect(() => {
        const st = document.documentElement.style
        const size = settings.get('appearance.font_size')
        const weight = settings.get('appearance.font_weight')
        if (size && size !== 16) st.setProperty('--fs', String(size / 16))
        else st.removeProperty('--fs')
        if (weight && weight !== 'auto') st.setProperty('--fw', weight)
        else st.removeProperty('--fw')
      })
      // скругление капсул и обложки мини-плеера (Плеер → Мини плеер → Форма / Обложка)
      $effect(() => {
        const st = document.documentElement.style
        st.setProperty('--cap-k', String(Math.max(0, Math.min(100, settings.get('mini.shape_round'))) / 100))
        st.setProperty('--cover-k', String(Math.max(0, Math.min(100, settings.get('mini.cover_round'))) / 100))
      })
      $effect(() => {
        const r = RADII[settings.get('appearance.corner_radius')] ?? RADII.rounded
        const st = document.documentElement.style
        ;(['--radius-s', '--radius-m', '--radius-l', '--radius-xl'] as const).forEach((k, i) => st.setProperty(k, `${r[i]}px`))
      })
    })
  }

  /** Текущие оси стиля из настроек. */
  get axes(): StyleAxes {
    return Object.fromEntries(AXES.map((a) => [a, settings.get(axisKey(a))])) as unknown as StyleAxes
  }

  /** Текущий ярлык выводится из осей. Переопределения файла не превращаются в обычную запись настройки. */
  get activeStyle(): string {
    return matchStyle(settings.get('appearance.style'), this.axes, settings.get('appearance.custom_styles'))
  }

  /** Один раз ставит «Классику» (новый основной вид) — потом выбор в «Стиле» остаётся за человеком. */
  private switchToClassic() {
    if (settings.normalValue('appearance.classic_switched')) return
    this.applyStyle('classic', 'system')
    settings.set('appearance.corner_radius', 'soft', 'system')
    settings.set('appearance.classic_switched', true, 'system')
  }

  /** Один раз ставит панель Sonar тем, у кого была прежняя колонка значков; компактный, круглый и
   *  плавающий стиль — осознанный выбор, их не трогаем. */
  private switchToSonarRail() {
    if (settings.normalValue('tabs.sonar_switched')) return
    if (settings.normalValue('tabs.style') === 'default') settings.set('tabs.style', 'sonar', 'system')
    settings.set('tabs.sonar_switched', true, 'system')
  }

  /** Один раз переводит с прежнего умолчательного «Чёлка» на «Вкладки в заголовке»; после — выбор за человеком.
   *  Идёт после switchToSonarRail: тот трогает только `default`, этот только `notch` — друг другу не мешают. */
  private switchToTitlebar() {
    // база не ответила — в values умолчания: флаг не ставим, иначе сохранённая «Чёлка» не переведётся никогда
    if (settings.loadFailed || settings.normalValue('tabs.titlebar_switched') === true) return
    const style = settings.normalValue('tabs.style')
    const target = titlebarSwitchTarget(false, typeof style === 'string' ? style : '')
    if (target) settings.set('tabs.style', target, 'system')
    settings.set('tabs.titlebar_switched', true, 'system')
  }

  /** Выбрать готовый или свой стиль — ставит все оси. */
  applyStyle(id: string, source: 'user' | 'system' = 'user') {
    const axes = styleAxes(id, settings.get('appearance.custom_styles'))
    if (!axes) return
    for (const a of AXES) settings.set(axisKey(a), axes[a] as never, source)
    settings.set('appearance.style', id, source)
  }

  /** Сохранить текущие оси своим стилем; вернёт его id (`custom:<id>`). */
  saveStyle(name: string): string {
    const list = settings.get('appearance.custom_styles')
    const own = newCustom(name, this.axes, list)
    settings.set('appearance.custom_styles', [...list, own])
    if (!settings.hasProfileOverride('appearance.custom_styles')) settings.set('appearance.style', CUSTOM_STYLE_PREFIX + own.id)
    return CUSTOM_STYLE_PREFIX + own.id
  }

  renameStyle(id: string, name: string) {
    const clean = name.trim().slice(0, 40)
    if (!clean) return
    settings.set(
      'appearance.custom_styles',
      settings.get('appearance.custom_styles').map((c) => (CUSTOM_STYLE_PREFIX + c.id === id ? { ...c, name: clean } : c)),
    )
  }

  deleteStyle(id: string) {
    settings.set(
      'appearance.custom_styles',
      settings.get('appearance.custom_styles').filter((c) => CUSTOM_STYLE_PREFIX + c.id !== id),
    )
    if (!settings.hasProfileOverride('appearance.custom_styles') && settings.get('appearance.style') === id) settings.set('appearance.style', 'custom')
  }

  setEnabled(on: boolean) {
    settings.set('appearance.cover_theme', on)
  }

  /** Готовая тема выключает «Под трек». */
  setPreset(id: string) {
    settings.set('appearance.preset', id)
    settings.set('appearance.cover_theme', false)
  }

  /** Системная тема светлая (для «Как в системе»), следим на лету. */
  private systemLight = $state(typeof matchMedia === 'function' && matchMedia('(prefers-color-scheme: light)').matches)

  /** Светлая ли сейчас тема (Интерфейс → Вид → Тема). */
  get light() {
    const mode = settings.get('appearance.mode')
    return mode === 'light' || (mode === 'system' && this.systemLight)
  }

  private req = 0

  private async apply(input: ApplyInput) {
    const ticket = ++this.req
    const { cover, url } = input
    if (!cover || !url) return this.paint(input, null)
    // Один запрос и один номер до конца загрузки. Пока новая обложка ещё ждёт свои 180 мс,
    // запоздалый ответ прошлой уже не может вернуть её цвет.
    const pending = coverInfo(url)
    if (coverPending(cover, url)) {
      const state = await settleCover(url, ticket, () => this.req, () => pending)
      if (state === 'stale' || ticket !== this.req) return
      if (state === 'neutral') this.paint(input, null, true)
    }
    const info = await pending
    if (ticket === this.req) this.paint(input, info)
  }

  private paint(input: ApplyInput, info: CoverInfo | null, waiting = false) {
    const { cover, preset, surface, light, glass, strength, tint } = input
    const p = PRESETS.find((x) => x.id === preset) ?? PRESETS[0]
    const neutral = cover && (waiting || !!info?.automaticNeutral)
    const c = cover ? (neutral ? null : (info?.accent ?? info?.base ?? null)) : p.accent
    if (cover) this.accent = c
    const root = document.documentElement
    // AMOLED — чистый чёрный, в светлой теме его нет
    root.classList.toggle('amoled', !cover && !!p.black && !light)
    root.classList.toggle('light', light)
    root.style.colorScheme = light ? 'light' : 'dark'
    const st = root.style
    const SHADE = ['--bg', '--surface-0', '--surface-0-solid', '--surface-1', '--surface-2', '--surface-3']
    // все цвета — по формулам OKLCH выбранной поверхности (palette.ts): обложка или готовая тема
    // дают оттенок, серая — монохром
    // под обложку поверхности ещё и уходят за её светлотой (Интерфейс → Тема → Сила)
    const shift = info ? { strength: strength in COVER_STRENGTH ? strength : 'medium', lightness: info.lightness, confirmedColor: cover && !neutral && !info.automaticNeutral } : null
    // подкраска: «Спокойно» / «Весь интерфейс» / «Два цвета» (фон — основной цвет обложки)
    const paint = { tint: TINTS.includes(tint) ? tint : 'full', tone: neutral ? null : (info?.base ?? null) }
    const t = themeFrom(c, surface in SURFACE_IDS ? surface : 'classic', light, shift, paint)
    // Solid palette tones, never affected by the separate window-opacity setting.
    // Full-screen text is white; keep its own dark tone even when the app is light.
    const dark = light ? themeFrom(c, surface in SURFACE_IDS ? surface : 'classic', false, shift, paint) : t
    st.setProperty('--player-matte-tone', t.vars['--surface-2'])
    st.setProperty('--player-matte-dark', oklch({ ...dark.lch.s2, l: 0.32 }))
    // Нейтральный постер клипа. Анимированная обложка сохраняет собственную палитру.
    root.classList.toggle('neutral-cover', neutral)
    root.dataset.surface = surface
    for (const k of DECOR_VARS) if (!(k in t.vars)) st.removeProperty(k)
    // прозрачность: фон окна — с альфой непрозрачности, карточки чуть плотнее (текст читается)
    if (glass < 1) {
      t.vars['--bg'] = oklch(t.lch.bg, glass)
      t.vars['--surface-0'] = oklch(t.lch.s0, Math.min(1, glass + 0.08))
      t.vars['--surface-1'] = oklch(t.lch.s1, Math.min(1, glass + 0.12))
      t.vars['--surface-2'] = oklch(t.lch.s2, Math.min(1, glass + 0.16))
      t.vars['--surface-3'] = oklch(t.lch.s3, Math.min(1, glass + 0.2))
    }
    // AMOLED — свой чистый чёрный фон и поверхности (tokens.css), их не трогаем
    const black = root.classList.contains('amoled')
    for (const [k, v] of Object.entries(t.vars)) {
      if (black && SHADE.includes(k)) st.removeProperty(k)
      else st.setProperty(k, v)
    }
  }
}

export const theme = new Theme()
