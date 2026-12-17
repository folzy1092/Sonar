// CI (windows.yml): собирает latest.json для tauri-plugin-updater из подписанного установщика NSIS.
// Текст совпадает с публичным GitHub Release. Запуск из windows/:
//   node scripts/latest-json.mjs <tag> <notes.md> > latest.json
// Версия в подписи и ленте должна совпасть с tauri.conf.json, включая метаданные +N.
import { readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'

const [, , tag, notesFile] = process.argv
if (!tag || !notesFile) throw new Error('нужны тег релиза и файл публичных заметок')

const conf = JSON.parse(readFileSync('src-tauri/tauri.conf.json', 'utf8'))
const version = conf.version
const dir = process.env.NSIS_DIR ?? 'src-tauri/target/release/bundle/nsis'
const exe = readdirSync(dir).find((f) => f.endsWith('-setup.exe') && f.includes(`_${version}_`))
if (!exe) throw new Error(`нет установщика ${version} в ${dir}`)
const signature = readFileSync(join(dir, `${exe}.sig`), 'utf8').trim()

const notes = readFileSync(notesFile, 'utf8').trim()

// CI загружает побайтовую копию под постоянным именем, без преобразования символов GitHub.
const asset = 'Sonar-setup.exe'
const out = {
  version,
  notes,
  pub_date: new Date(process.env.SONAR_RELEASE_AT ? Number(process.env.SONAR_RELEASE_AT) * 1000 : Date.now()).toISOString(),
  platforms: {
    'windows-x86_64': {
      signature,
      url: `https://github.com/folzy1092/Sonar/releases/download/${encodeURIComponent(tag)}/${asset}`,
    },
  },
}
process.stdout.write(JSON.stringify(out, null, 2) + '\n')
