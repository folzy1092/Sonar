// Сторож заглушек «до сервера»: сервер Sonar работает (try-sonar.ru), поэтому ни в интерфейсе, ни в словарях,
// ни в комментариях не должно остаться обещаний «появится с сервером» и кнопок, выключенных «до сервера».
// Ловит фронт (`src/`, вместе со словарями), Rust (`src-tauri/src/`) и iPhone (`../ios/Sonar`, свой сторож на Swift
// не нужен — Mac для тестов нет). Сервер не сканируем: там «до сервера» — про доставку запросов. Фраза в списке — с причиной.
import { existsSync, readdirSync, readFileSync } from 'node:fs'
import { join, relative } from 'node:path'
import { describe, expect, it } from 'vitest'

const ROOT = join(__dirname, '..', '..')
const DIRS = ['src', 'src-tauri/src', '../ios/Sonar', '../ios/SonarWidget']
const EXT = /\.(ts|svelte|rs|swift)$/
/** Сам сторож перечисляет запрещённые фразы — его не проверяем. */
const SELF = 'src/lib/no-stale-server-stubs.test.ts'

/** Запрещённые фразы (без учёта регистра): */
const FORBIDDEN: { re: RegExp; why: string }[] = [
  { re: /до сервера/i, why: 'сервер уже есть — «до сервера» значит заглушка или устаревший комментарий' },
  { re: /вместе с сервером/i, why: 'обещание «появится вместе с сервером» — сервер появился' },
  { re: /появит\S* с сервером/i, why: 'то же обещание короче: «появится с сервером»' },
  { re: /заработа\S* с сервером/i, why: '«заработает с сервером» — кнопка-заглушка' },
  { re: /появится сервер/i, why: '«когда появится сервер» — сервер появился' },
  { re: /сервера (sonar )?пока нет|пока сервера/i, why: '«сервера пока нет» — неправда с 0.4.0' },
  { re: /ждут? сервер/i, why: '«ждёт сервер» — функция-заглушка' },
  { re: /будущего сервера/i, why: '«для будущего сервера» — сервер уже работает' },
  { re: /сервер ещё не подключ/i, why: 'старая ошибка синка «сервер ещё не подключён»' },
  { re: /releases\/latest/i, why: 'сборки отдаёт сайт (`/downloads/…`), GitHub Releases клиенты не опрашивают' },
]

function files(dir: string): string[] {
  return readdirSync(dir, { withFileTypes: true }).flatMap((e) => {
    const p = join(dir, e.name)
    if (e.isDirectory()) return e.name === 'target' || e.name.startsWith('target-') ? [] : files(p)
    return EXT.test(e.name) ? [p] : []
  })
}

describe('заглушки «до сервера»', () => {
  const all = DIRS.filter((d) => existsSync(join(ROOT, d)))
    .flatMap((d) => files(join(ROOT, d)))
    .map((p) => relative(ROOT, p).replaceAll('\\', '/'))
    .filter((p) => p !== SELF)

  it('файлы нашлись', () => {
    expect(all.length).toBeGreaterThan(300)
    expect(all.some((p) => p.endsWith('.rs'))).toBe(true)
    // в CI Windows репо целиком — строки iPhone тоже под сторожем
    if (existsSync(join(ROOT, '../ios/Sonar'))) expect(all.some((p) => p.endsWith('.swift'))).toBe(true)
  })

  it('ни одной запрещённой фразы', () => {
    const hits: string[] = []
    for (const p of all) {
      readFileSync(join(ROOT, p), 'utf8')
        .split('\n')
        .forEach((line, i) => {
          for (const f of FORBIDDEN) if (f.re.test(line)) hits.push(`${p}:${i + 1} — ${f.why}`)
        })
    }
    expect(hits).toEqual([])
  })
})
