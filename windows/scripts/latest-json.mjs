// CI (windows.yml): собирает latest.json для tauri-plugin-updater из подписанного установщика NSIS.
// Заметки берутся из updates/changelog.json (запись этой версии), иначе из env RELEASE_NOTES. Запуск из windows/:
//   node scripts/latest-json.mjs <tag> [<номер сборки>] > latest.json
// Номер сборки (CI: github.run_number) — второй аргумент или env SONAR_BUILD: `version` в ленте = `X.Y.Z+N`,
// где X.Y.Z — из tauri.conf.json. Без номера — просто X.Y.Z. Установщик и заметки ищутся по X.Y.Z.
import { readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'

const tag = process.argv[2]
if (!tag) throw new Error('нужен тег релиза, например windows-v0.1.0')

const conf = JSON.parse(readFileSync('src-tauri/tauri.conf.json', 'utf8'))
const version = conf.version
const build = (process.argv[3] ?? process.env.SONAR_BUILD ?? '').trim()
if (build && !/^\d+$/.test(build)) throw new Error(`номер сборки должен быть числом, а не «${build}»`)
const feedVersion = build ? `${version}+${build}` : version
const dir = process.env.NSIS_DIR ?? 'src-tauri/target/release/bundle/nsis'
const exe = readdirSync(dir).find((f) => f.endsWith('-setup.exe') && f.includes(version))
if (!exe) throw new Error(`нет установщика ${version} в ${dir}`)
const signature = readFileSync(join(dir, `${exe}.sig`), 'utf8').trim()

let notes = ''
try {
  const log = JSON.parse(readFileSync('../updates/changelog.json', 'utf8'))
  const entry = log.find((e) => e.version === version && (!e.platform || e.platform === 'windows'))
  if (entry) notes = entry.changes.map((c) => `- ${c}`).join('\n')
} catch {
  // без заметок — клиент покажет «Описание обновления отсутствует»
}
// авто-версия из CI (нет записи в changelog) — сообщения коммитов с прошлого релиза
if (!notes && process.env.RELEASE_NOTES) notes = process.env.RELEASE_NOTES.trim()

const asset = exe.replaceAll(' ', '.')
const out = {
  version: feedVersion,
  notes,
  pub_date: new Date().toISOString(),
  platforms: {
    'windows-x86_64': {
      signature,
      url: `https://github.com/folzy1092/Sonar/releases/download/${encodeURIComponent(tag)}/${asset}`,
    },
  },
}
process.stdout.write(JSON.stringify(out, null, 2) + '\n')
