// Windows only. Generates packaged icon assets from canonical brand/app-icons/puff.svg.
// Run npm install in windows first, then node scripts/fixed-app-icon.mjs.
import { readFileSync, writeFileSync, mkdtempSync, readdirSync, copyFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { resolve, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'
import { execFileSync } from 'node:child_process'
const windows = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const dest = resolve(windows, 'src-tauri/icons')
const source = readFileSync(resolve(windows, '../brand/app-icons/puff.svg'), 'utf8')
const tile = source.replace(/(<svg[^>]*>)([\s\S]*)<\/svg>/, (_, open, inner) => {
  const match = inner.match(/^([\s\S]*?<\/defs>)([\s\S]*)$/)
  if (!match) throw new Error('Invalid canonical icon')
  return `${open}${match[1]}
  <clipPath id="tile"><rect x="32" y="32" width="960" height="960" rx="224"/></clipPath>
  <g clip-path="url(#tile)"><g transform="translate(512 512) scale(0.9375) translate(-512 -512)">${match[2]}</g></g>
</svg>`
})
const svg = resolve(dest, 'sonar_icon_windows.svg')
writeFileSync(svg, tile)
const temporary = mkdtempSync(resolve(tmpdir(), 'sonar-win-icons-'))
try {
  const cli = resolve(windows, 'node_modules/.bin', process.platform === 'win32' ? 'tauri.cmd' : 'tauri')
  execFileSync(cli, ['icon', svg, '--output', temporary], { cwd: windows, stdio: 'inherit', shell: process.platform === 'win32' })
  for (const name of readdirSync(temporary).filter(x=>x.endsWith('.png') || x==='icon.ico')) copyFileSync(resolve(temporary,name), resolve(dest,name))
} finally { rmSync(temporary, { recursive: true, force: true }) }
