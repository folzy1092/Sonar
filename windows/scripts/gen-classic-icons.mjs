// Генератор src/components/classic-icons.ts: свои значки вида «Классика» (design/classic/icons/*.svg, выгрузка —
// design/classic/tools/export-icons.mjs). Сетка 24×24, линия — `appearance.icon_stroke`, залитые части — с
// `fill="currentColor" stroke="none"` прямо в теле. Наше имя → файл прототипа; чего нет — остаётся MingCute.
// Запуск: node scripts/gen-classic-icons.mjs (после правки MAP или значков прототипа).
import { readFileSync, writeFileSync } from 'node:fs'

const DIR = new URL('../../design/classic/icons/', import.meta.url)

/** Наше имя (`components/icons.ts`) → [контур, заливка?] из прототипа. */
const MAP = {
  home: ['home'], search: ['search'], library: ['folder'], settings: ['settings'],
  play: ['play'], pause: ['pause'], prev: ['prev'], next: ['next'], repeat: ['repeat'], shuffle: ['shuffle'],
  heart: ['heart', 'heart-fill'], clock: ['clock'], history: ['clock'], volume: ['vol-high'],
  dots: ['more'], dislike: ['thumb-down'], check: ['check'], lyrics: ['lyrics'], queue: ['queue'],
  music: ['note'], link: ['link'], user: ['user'], download: ['download'], plus: ['plus'], refresh: ['refresh'],
  chevronLeft: ['chev-l'], chevronRight: ['chev-r'], chevronDown: ['chev-d'], eyeClosed: ['hide'], eyeOff: ['hide'],
  expand: ['expand'], maximize: ['expand'], equalizer: ['eq'], adjustments: ['eq'], x: ['close'], palette: ['palette'],
  info: ['info'], chart: ['stats'], bars: ['stats'], playlist: ['playlist'], trash: ['trash'], disc: ['disc'],
  vinyl: ['disc'], copy: ['copy'], monitor: ['monitor'], lock: ['lock'], bell: ['bell'], waveform: ['signal'],
}

const body = (file) => {
  const svg = readFileSync(new URL(`${file}.svg`, DIR), 'utf8')
  // id из редактора прототипа не нужны: значок повторяется в каждой строке, одинаковые id ломают HTML
  const inner = svg.slice(svg.indexOf('>') + 1, svg.lastIndexOf('</svg>')).replace(/\s+id="[^"]*"/g, '').trim()
  if (!inner) throw new Error(`пустой значок ${file}`)
  return inner
}

const lines = Object.entries(MAP).map(([name, [line, fill]]) => {
  const item = { line: body(line), ...(fill ? { fill: body(fill) } : {}) }
  return `  ${name}: ${JSON.stringify(item)},`
})

writeFileSync(new URL('../src/components/classic-icons.ts', import.meta.url), `// Сгенерировано scripts/gen-classic-icons.mjs из design/classic/icons — не править руками.
// Значки вида «Классика» (поверхность \`classic\`): тело SVG, линия — currentColor, толщина — \`appearance.icon_stroke\`.
export const classicIcons: Partial<Record<string, { line: string; fill?: string }>> = {
${lines.join('\n')}
}
`)
console.log(`classic-icons.ts: ${lines.length} значков`)
