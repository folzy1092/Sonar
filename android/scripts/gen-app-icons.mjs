// Значки приложения Android: слои адаптивных значков и плитки выбора в настройках — из тех же SVG, что у ПК и iPhone
// (`brand/app-icons/<id>.svg`, делает `brand/app-icons/build.mjs`).
//   app/src/main/res/drawable-nodpi/launcher_bg_<id>.png    — фон адаптивного значка 108 dp (432 px): плитка на всю площадь
//   app/src/main/res/drawable-nodpi/icon_preview_<id>.png   — плитка выбора в «Значок приложения» (192 px)
// «Стекло» (основной) в лаунчере остаётся векторным (`launcher_foreground.xml`), для него — только плитка.
// Адаптивный значок обрезается маской на 66 из 108 dp, поэтому плитку SVG уменьшаем до ~69 dp, а фон за ней растягиваем
// краевым цветом градиента (градиенты фона переводим в `userSpaceOnUse`, чтобы плитка осталась такой же, как в оригинале).
// Нужен `rsvg-convert` (librsvg: `brew install librsvg`). Запуск: cd android/scripts && node gen-app-icons.mjs
import { execFileSync } from 'node:child_process'
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

const IDS = ['glass', 'flat', 'bevel', 'puff', 'block', 'echo', 'well', 'chrome', 'carved', 'light', 'black', 'white']
const TILE = 1024
const LAYER_DP = 108
const TILE_DP = 69.2 // плитка по ширине — как знак в `launcher_foreground.xml` (63,5 dp знака при масштабе 1)
const LAYER_PX = 432
const PREVIEW_PX = 192

const brandDir = new URL('../../brand/app-icons/', import.meta.url)
const outDir = new URL('../app/src/main/res/drawable-nodpi/', import.meta.url)
mkdirSync(outDir, { recursive: true })

const canvas = Math.round((TILE * LAYER_DP) / TILE_DP)
const offset = -Math.round((canvas - TILE) / 2)

/** Фон за пределами плитки: градиент задан в пикселях плитки, прямоугольник — шире холста. */
function adaptiveSvg(source) {
  return source
    .replace(/<svg ([^>]*?)viewBox="0 0 1024 1024" width="1024" height="1024"/, `<svg $1viewBox="${offset} ${offset} ${canvas} ${canvas}" width="${canvas}" height="${canvas}"`)
    .replace(/<linearGradient id="(bg|slab)" x1="0" y1="0" x2="([01])" y2="1">/g,
      (_, id, x2) => `<linearGradient id="${id}" gradientUnits="userSpaceOnUse" x1="0" y1="0" x2="${Number(x2) * TILE}" y2="${TILE}">`)
    .replace(/<rect width="1024" height="1024"/, `<rect x="${offset}" y="${offset}" width="${canvas}" height="${canvas}"`)
}

function render(svg, size, file) {
  execFileSync('rsvg-convert', ['-w', String(size), '-h', String(size), '-o', fileURLToPath(new URL(file, outDir))], { input: svg })
}

for (const id of IDS) {
  const source = readFileSync(new URL(`${id}.svg`, brandDir), 'utf8')
  render(source, PREVIEW_PX, `icon_preview_${id}.png`)
  if (id !== 'glass') render(adaptiveSvg(source), LAYER_PX, `launcher_bg_${id}.png`)
}

// адаптивные значки альтернативных имён: фон — плитка, знак уже на ней, поэтому передний слой пустой
for (const id of IDS.filter((i) => i !== 'glass')) {
  const xml = `<?xml version="1.0" encoding="utf-8"?>
<!-- Сгенерировано android/scripts/gen-app-icons.mjs. Руками не править. -->
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/launcher_bg_${id}" />
    <foreground android:drawable="@android:color/transparent" />
    <monochrome android:drawable="@drawable/launcher_monochrome" />
</adaptive-icon>
`
  writeFileSync(fileURLToPath(new URL(`../app/src/main/res/mipmap-anydpi/ic_launcher_${id}.xml`, import.meta.url)), xml)
}
console.log(`значки: ${IDS.length} плиток, ${IDS.length - 1} адаптивных`)
