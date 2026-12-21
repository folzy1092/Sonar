// node windows/tests/playlist-access/preview.mjs /tmp/playlist.html
// Отдельная локальная демонстрация. Работает из файла, без сервера или аккаунта.
import { readFileSync, writeFileSync } from 'node:fs'
import ts from 'typescript'

const bytes = path => readFileSync(new URL(path, import.meta.url))
const read = path => bytes(path).toString('utf8')
const inline = path => bytes(path).toString('base64')
const moduleSource = path => ts.transpileModule(read(path), {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ES2022 },
}).outputText.replaceAll('export ', '')

if (!process.argv[2]) throw new Error('Укажи путь к HTML для просмотра')
const covers = [13, 15, 18, 19, 20, 21, 23, 24, 31, 39]
const art = Object.fromEntries(covers.map(n => [n, 'data:image/jpeg;base64,' + inline(`../../../site/public/shots/cv-${n}.jpg`)]))
const font = read('../../src/theme/fonts.css').split("@font-face {").slice(1, 3)
  .map(face => '@font-face {' + face.replace(/url\('([^']+)'\)/, (_, path) =>
    `url(data:font/woff2;base64,${inline(path)})`)).join('\n')
const assets = ['../../src/components/classic-icons.ts', '../../src/components/icons.ts', '../../src/lib/playlist-access.ts']
const view = read('preview.html')
  .replace('/* THEME */', () => font + read('../../src/theme/tokens.css'))
  .replace('/* SONAR */', () => assets.map(moduleSource).join('\n') + '\nconst art = ' + JSON.stringify(art))
writeFileSync(process.argv[2], view)
