// Генератор словарей Android: app/src/main/assets/i18n/<язык>.json из windows/src/i18n/<язык>/*.ts — те же
// ключи (русская строка), те же переводы, что у ПК и iPhone (`ios/scripts/gen-i18n.mjs`). Строки, которых на
// ПК нет, — руками в android/i18n/extra.<язык>.json (они главнее сгенерированных).
// Запуск: cd android/scripts && node gen-i18n.mjs
import { existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs'

const LANGS = ['en', 'uk', 'es', 'de', 'pl']
const windowsRoot = new URL('../../windows/src/i18n/', import.meta.url)
const extraRoot = new URL('../i18n/', import.meta.url)
const outRoot = new URL('../app/src/main/assets/i18n/', import.meta.url)

// как в ios/scripts/gen-i18n.mjs: словари ПК — `export default { … }`, разбираем без компилятора TS
function loadWindows(lang) {
  const out = {}
  const dir = new URL(`${lang}/`, windowsRoot)
  for (const name of readdirSync(dir).filter((n) => n.endsWith('.ts')).sort()) {
    const src = readFileSync(new URL(name, dir), 'utf8')
      .replace(/^\s*\/\/.*$/gm, '')
      .replace(/export\s+default/, 'return')
      .replace(/\}\s*satisfies[^\n]*/, '}')
    Object.assign(out, new Function(src)())
  }
  return out
}

function loadExtra(lang) {
  const file = new URL(`extra.${lang}.json`, extraRoot)
  return existsSync(file) ? JSON.parse(readFileSync(file, 'utf8')) : {}
}

function sorted(dict) {
  return Object.fromEntries(Object.keys(dict).sort().map((k) => [k, dict[k]]))
}

mkdirSync(outRoot, { recursive: true })
for (const lang of LANGS) {
  const windows = loadWindows(lang)
  const extra = loadExtra(lang)
  const merged = sorted({ ...windows, ...extra })
  writeFileSync(new URL(`${lang}.json`, outRoot), JSON.stringify(merged, null, 1) + '\n')
  console.log(`${lang}: ${Object.keys(merged).length} (windows ${Object.keys(windows).length}, extra ${Object.keys(extra).length})`)
}
