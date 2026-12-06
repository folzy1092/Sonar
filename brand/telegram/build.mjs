// Аватары Telegram-чатов Sonar: знак из app-icons на своём фоне, чтобы чат отличался от Support и канала.
// Запуск: node brand/telegram/build.mjs (нужен @resvg/resvg-js из brand/app-icons).
import { readFileSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const require = createRequire(join(here, '../app-icons/package.json'))
const { Resvg } = require('@resvg/resvg-js')
const mark = readFileSync(join(here, '../app-icons/echo.svg'), 'utf8').match(/id="all" d="([^"]*)"/)[1]

const variants = {
  // светлый: в списке чатов сразу видно, что это не тёмные Support и канал
  'chat-light': { bg: ['#f4f4f6', '#d9d9de'], fg: '#0b0b0d' },
  // Sonar Deep Lounge: глубокий тёмно-синий — «глубина», не путается ни с чёрными Support и каналом, ни со светлым чатом
  'deep-lounge': { bg: ['#1b2a6b', '#05081c'], fg: '#e9ecff' },
}

for (const [name, v] of Object.entries(variants)) {
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1024 1024" width="1024" height="1024">
  <defs><linearGradient id="bg" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="${v.bg[0]}"/><stop offset="1" stop-color="${v.bg[1]}"/></linearGradient></defs>
  <rect width="1024" height="1024" fill="url(#bg)"/>
  <g transform="translate(512 512) scale(0.78) translate(-512 -512)"><path d="${mark}" fill="${v.fg}"/></g>
</svg>`
  writeFileSync(join(here, `${name}.svg`), svg)
  writeFileSync(join(here, `${name}.png`), new Resvg(svg, { fitTo: { mode: 'width', value: 640 } }).render().asPng())
  console.log(name)
}
