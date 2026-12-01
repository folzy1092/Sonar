// Сторож заглушек «до сервера»: сайт и API живут на одном сервере (try-sonar.ru), поэтому ни на страницах, ни в
// словарях, ни в комментариях не должно остаться обещаний «появится с сервером» и ссылок на GitHub Pages / Releases.
// Пара — `windows/src/lib/no-stale-server-stubs.test.ts`. Фраза в списке — с причиной.
import { readdirSync, readFileSync } from 'node:fs'
import { join, relative } from 'node:path'
import { describe, expect, it } from 'vitest'

const ROOT = join(__dirname, '..', '..')
const EXT = /\.(ts|astro|mjs)$/
/** Сам сторож перечисляет запрещённые фразы — его не проверяем. */
const SELF = 'src/lib/no-stale-server-stubs.test.ts'

/** Запрещённые фразы (без учёта регистра): */
const FORBIDDEN: { re: RegExp; why: string }[] = [
  { re: /до сервера/i, why: 'сервер уже есть — «до сервера» значит заглушка или устаревший комментарий' },
  { re: /вместе с сервером/i, why: 'обещание «появится вместе с сервером» — сервер появился' },
  { re: /появит\S* с сервером/i, why: 'то же обещание короче: «появится с сервером»' },
  { re: /заработа\S* с сервером/i, why: '«заработает с сервером» — кнопка-заглушка' },
  { re: /появится сервер/i, why: '«когда появится сервер» — сервер появился' },
  { re: /сервера (sonar )?пока нет|пока сервера|сервер sonar не запущен/i, why: '«сервера пока нет» — неправда с 0.4.0' },
  { re: /ждут? сервер/i, why: '«ждёт сервер» — функция-заглушка' },
  { re: /github pages/i, why: 'сайт отдаёт свой сервер (`web.py`), GitHub Pages выключены' },
  { re: /releases\/latest/i, why: 'сборки отдаёт сайт (`/downloads/…`), не GitHub Releases' },
]

function files(dir: string): string[] {
  return readdirSync(dir, { withFileTypes: true }).flatMap((e) => {
    const p = join(dir, e.name)
    if (e.isDirectory()) return files(p)
    return EXT.test(e.name) ? [p] : []
  })
}

describe('заглушки «до сервера»', () => {
  const all = files(join(ROOT, 'src'))
    .map((p) => relative(ROOT, p).replaceAll('\\', '/'))
    .filter((p) => p !== SELF)

  it('файлы нашлись', () => {
    expect(all.length).toBeGreaterThan(50)
    expect(all.some((p) => p.endsWith('.astro'))).toBe(true)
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
