// Генератор Android VectorDrawable: android/app/src/main/res/drawable/ic_<имя>.xml (контур) и
// ic_<имя>_fill.xml (заливка). Источник тот же, что у iOS и Windows: иконки MingCute (Apache-2.0), знаки сервисов
// из Simple Icons (CC0), brand/yandex-music-mono.svg и знак Sonar из brand/logo.svg.
// НАБОР ИКОНОК (MAP, BRANDS, BRAND_FILES) менять во всех трёх местах сразу:
//   ios/scripts/gen-icons.mjs, windows/scripts/gen-icons.mjs, android/scripts/gen-icons.mjs.
// MAP скопирован из ios-генератора (тот запускает запись файлов при импорте, поэтому не импортируем).
// Имена файлов — snake_case от наших имён: sortLines → ic_sort_lines. Цвет — белый: красит Compose через tint.
// Запуск: cd android/scripts && npm install && node gen-icons.mjs
import { readFileSync, writeFileSync, mkdirSync, readdirSync, unlinkSync } from 'node:fs'
import { createRequire } from 'node:module'

const require = createRequire(import.meta.url)
const svgpath = require('svgpath')
const set = require('@iconify-json/mingcute/icons.json')
const brands = require('@iconify-json/simple-icons/icons.json')

/** Наше имя → имя MingCute (без -line / -fill). */
const MAP = {
  stats: 'chart-bar', shield: 'shield',
  home: 'home-4', library: 'folder', search: 'search', settings: 'settings-3',
  play: 'play', pause: 'pause', next: 'skip-forward', prev: 'skip-previous',
  heart: 'heart', plus: 'add', filter: 'filter', sortLines: 'filter-2', sortArrows: 'transfer-vertical',
  more: 'more-2', moreH: 'more-1', back: 'left', chevronRight: 'right', chevronDown: 'down',
  check: 'check', close: 'close', shuffle: 'shuffle-2', repeatAll: 'repeat', repeatOne: 'repeat-one',
  edit: 'edit-2', download: 'download-2', listCheck: 'list-check-2', queue: 'playlist', share: 'share-2',
  wave: 'audio-waveform', user: 'circle-user', cloudOff: 'cloud-off', pin: 'pin', dislike: 'thumb-down-2',
  minusCircle: 'minus-circle', addCircle: 'add-circle', transfer: 'transfer-horizontal', bell: 'notification', history: 'history',
  link: 'link', trash: 'delete-2', drag: 'menu', music: 'music-2', lyrics: 'quote-left', time: 'time',
  refresh: 'refresh-2', info: 'information', lock: 'lock', album: 'album', mic: 'mic',
  bolt: 'flash', moon: 'moon', sun: 'sun', disc: 'disc', compass: 'compass', sparkles: 'sparkles', rain: 'drizzle',
  eyeClosed: 'eye-close', dash: 'minimize', square: 'square', palette: 'palette', capsule: 'layout-bottom', pic: 'pic', brush: 'brush', circle: 'round', grid: 'grid', layers: 'layers', translate: 'translate', textLines: 'align-left', sliders: 'settings-6', letterT: 'text-2', equalizer: 'settings-vertical',
  // Интерфейс → Вид / Вкладки / Профиль
  contrast: 'contrast', tabStandard: 'layout-bottom-close', tabRounded: 'layout-bottom-open', drop: 'drop', dropOff: 'droplet-off',
  background: 'background', imagePlus: 'image-plus', magic: 'magic-2', paintBrush: 'paint-brush', camera: 'camera', userEdit: 'user-edit', rectangle: 'rectangle',
  // Система: Статистика, Общее, Хранилище, экраны «с сервером»
  chart: 'chart-bar', pie: 'chart-pie', storage: 'storage', cloud: 'cloud', cloudSync: 'cloud-sync', shield: 'safe-shield', key: 'key-2',
  globe: 'globe', telegram: 'telegram', document: 'document', fire: 'fire', trophy: 'trophy', headphone: 'headphone', calendar: 'calendar',
  broom: 'broom', externalLink: 'external-link', server: 'server', exit: 'exit', clock: 'clock', fingerprint: 'fingerprint', userHeart: 'user-heart',
  arrowUp: 'arrow-up', arrowDown: 'arrow-down',
  // «Свежее» в Sonar Mix (docs/PACK_2.md §4)
  leaf: 'leaf',
  // Плеер: настройки Аудио / Вид плеера / Очередь / Жесты
  alignCenter: 'align-center', alignRight: 'align-right', volume: 'volume', volumeOff: 'volume-off', headphone: 'headphone',
  phoneCall: 'phone-call', fingerTap: 'finger-tap', arrowLeft: 'arrow-left', arrowRight: 'arrow-right', speaker: 'speaker',
  chartBar: 'chart-bar', playCircle: 'play-circle', thinLine: 'line', fullscreen: 'fullscreen', listExpand: 'list-expansion',
  listCollapse: 'list-collapse', crossfade: 'transfer-3', contrast: 'contrast', handFinger: 'hand-finger', waveLine: 'wave',
  // Аккаунт: вход, устройства, безопасность
  cellphone: 'cellphone', computer: 'computer', android: 'android-2', qrcode: 'qrcode-2', copy: 'copy-2',
  userAdd: 'user-add-2', enterDoor: 'enter-door', userSecurity: 'user-security',
}

/** Знаки сервисов — одна заливка (Simple Icons, 24×24). */
const BRANDS = { soundcloud: 'soundcloud' }
// Сервисы: знак YouTube Music
BRANDS.youtubeMusic = 'youtubemusic'
// значки сервисов на обложках Медиатеки (2026-11-19): VK и Spotify — Simple Icons; Яндекса там нет — знак из brand/
BRANDS.vk = 'vk'
BRANDS.spotify = 'spotify'
const BRAND_FILES = { yandexMusic: ['yandex-music-mono.svg', 48] }


/** Пути из тела SVG: данные `d` и правило заливки even-odd (атрибут fill-rule на самом path). */
const paths = (body) =>
  [...body.matchAll(/<path([^>]*)>/g)].flatMap((m) => {
    const d = m[1].match(/\sd="([^"]+)"/)
    return d ? [{ d: d[1], evenOdd: /fill-rule=["']evenodd["']/i.test(m[1]) }] : []
  })

/** Путь → только абсолютные M/L/C/Q/Z (дуги → кривые), числа до тысячных. */
function absolute(d) {
  const out = []
  let x = 0, y = 0, sx = 0, sy = 0
  svgpath(d).abs().unarc().unshort().iterate((seg) => {
    const [c, ...a] = seg
    switch (c) {
      case 'M': x = a[0]; y = a[1]; sx = x; sy = y; out.push(['M', x, y]); break
      case 'L': x = a[0]; y = a[1]; out.push(['L', x, y]); break
      case 'H': x = a[0]; out.push(['L', x, y]); break
      case 'V': y = a[0]; out.push(['L', x, y]); break
      case 'C': out.push(['C', ...a]); x = a[4]; y = a[5]; break
      case 'Q': out.push(['Q', ...a]); x = a[2]; y = a[3]; break
      case 'Z': out.push(['Z']); x = sx; y = sy; break
      default: throw new Error(`команда ${c}`)
    }
  })
  const n = (v) => String(Math.round(v * 1000) / 1000)
  return out.map(([c, ...a]) => [c, ...a.map(n)].join(' ')).join(' ')
}

const convert = (list, transform = (d) => d) =>
  list.map(({ d, evenOdd }) => ({ d: absolute(transform(d)), evenOdd }))

const icon = (n) => {
  const i = set.icons[n] ?? set.icons[set.aliases?.[n]?.parent]
  if (!i) throw new Error(`нет иконки ${n}`)
  return convert(paths(i.body))
}

/** sortLines → sort_lines */
const snake = (name) => name.replace(/[A-Z]/g, (c) => `_${c.toLowerCase()}`)

const entries = []
for (const [k, v] of Object.entries(MAP)) {
  entries.push({ name: k, line: icon(`${v}-line`), fill: icon(`${v}-fill`), size: 24 })
}
for (const [k, v] of Object.entries(BRANDS)) {
  const p = convert(paths(brands.icons[v].body))
  entries.push({ name: k, line: p, fill: p, size: 24 })
}
for (const [k, [file, size]] of Object.entries(BRAND_FILES)) {
  const svg = readFileSync(new URL(`../../brand/icon/${file}`, import.meta.url), 'utf8')
  const p = convert(paths(svg))
  entries.push({ name: k, line: p, fill: p, size })
}

// знак Sonar: viewBox логотипа сдвинут, приводим к квадрату 0…S с центровкой
const logoSvg = readFileSync(new URL('../../brand/logo.svg', import.meta.url), 'utf8')
const [vx, vy, vw, vh] = logoSvg.match(/viewBox="([^"]+)"/)[1].split(/\s+/).map(Number)
const side = Math.max(vw, vh)
const dx = -vx + (side - vw) / 2, dy = -vy + (side - vh) / 2
const logo = convert(paths(logoSvg), (d) => svgpath(d).translate(dx, dy).toString()).map((p) => ({ ...p, evenOdd: true }))
entries.push({ name: 'logo', line: logo, fill: logo, size: side })

const GENERATED_MARK = 'Сгенерировано android/scripts/gen-icons.mjs'
const vector = (list, size) => {
  const body = list
    .map(({ d, evenOdd }) => `    <path\n        android:fillColor="#FFFFFFFF"${evenOdd ? '\n        android:fillType="evenOdd"' : ''}\n        android:pathData="${d}" />`)
    .join('\n')
  return `<?xml version="1.0" encoding="utf-8"?>
<!-- ${GENERATED_MARK}. Руками не править: набор — MAP в генераторе. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp"
    android:height="24dp"
    android:viewportWidth="${size}"
    android:viewportHeight="${size}">
${body}
</vector>
`
}

const dir = new URL('../app/src/main/res/drawable/', import.meta.url)
mkdirSync(dir, { recursive: true })
// прошлая выдача генератора убирается по пометке в файле (чужие ic_*.xml, например значок приложения, не трогаем)
for (const f of readdirSync(dir)) {
  if (/^ic_.*\.xml$/.test(f) && readFileSync(new URL(f, dir), 'utf8').includes(GENERATED_MARK)) unlinkSync(new URL(f, dir))
}
for (const e of entries) {
  const base = `ic_${snake(e.name)}`
  writeFileSync(new URL(`${base}.xml`, dir), vector(e.line, e.size))
  writeFileSync(new URL(`${base}_fill.xml`, dir), vector(e.fill, e.size))
}
console.log(`иконок: ${entries.length} (файлов: ${entries.length * 2})`)
