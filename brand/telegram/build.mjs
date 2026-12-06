// Аватары Telegram-чатов Sonar: знак S из app-icons, у каждого чата свой цвет, чтобы в списке чатов не путались
// с чёрными Support и каналом. Запуск: node brand/telegram/build.mjs (нужен @resvg/resvg-js из brand/app-icons).
import { readFileSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const require = createRequire(join(here, '../app-icons/package.json'))
const { Resvg } = require('@resvg/resvg-js')
const mark = readFileSync(join(here, '../app-icons/echo.svg'), 'utf8').match(/id="all" d="([^"]*)"/)[1]

// Тот же вид, что у тёмного значка приложения (app-icons/echo.svg): вертикальный градиент и знак, без украшений.
// bg: верх → низ, fg: знак
const variants = {
  // Sonar Deep Lounge: глубокий винный
  'deep-lounge': { bg: ['#5c1027', '#1f040c'], fg: '#ffffff' },
  // Sonar Chat: насыщенный изумрудный
  'chat': { bg: ['#0f5b4c', '#04201a'], fg: '#ffffff' },
}

function svgOf(v) {
  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1024 1024" width="1024" height="1024">
  <defs><linearGradient id="bg" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="${v.bg[0]}"/><stop offset="1" stop-color="${v.bg[1]}"/></linearGradient></defs>
  <rect width="1024" height="1024" fill="url(#bg)"/>
  <g transform="translate(512 512) scale(0.78) translate(-512 -512)"><path d="${mark}" fill="${v.fg}"/></g>
</svg>`
}

for (const [name, v] of Object.entries(variants)) {
  const svg = svgOf(v)
  const png = new Resvg(svg, { fitTo: { mode: 'width', value: 640 } }).render().asPng()
  writeFileSync(join(here, `${name}.svg`), svg)
  writeFileSync(join(here, `${name}.png`), png)
  console.log(name)
}
