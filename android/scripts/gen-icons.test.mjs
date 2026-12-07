// Проверка выдачи gen-icons.mjs: файлы лежат в дереве (их коммитим), каждый — валидный <vector>.
// Запуск: cd android/scripts && node --test
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { existsSync, readFileSync, readdirSync } from 'node:fs'

const dir = new URL('../app/src/main/res/drawable/', import.meta.url)
const read = (file) => readFileSync(new URL(file, dir), 'utf8')

const CORE = ['home', 'library', 'search', 'settings', 'play', 'pause', 'heart']
const VARIANTS = ['', '_fill']

/** Проверка одного XML: корень <vector>, viewport, хотя бы один path с непустыми данными. */
function assertValidVector(file) {
  const xml = read(file)
  assert.match(xml, /^<\?xml version="1\.0" encoding="utf-8"\?>/, `${file}: нет XML-заголовка`)
  assert.match(xml, /<vector\s[^>]*xmlns:android="http:\/\/schemas\.android\.com\/apk\/res\/android"/, `${file}: нет <vector>`)
  assert.match(xml, /<\/vector>\s*$/, `${file}: <vector> не закрыт`)
  const width = Number(xml.match(/android:viewportWidth="([\d.]+)"/)?.[1])
  const height = Number(xml.match(/android:viewportHeight="([\d.]+)"/)?.[1])
  assert.ok(width > 0 && height > 0, `${file}: нет viewportWidth/viewportHeight`)
  const data = [...xml.matchAll(/android:pathData="([^"]*)"/g)].map((m) => m[1].trim())
  assert.ok(data.length > 0, `${file}: нет <path android:pathData>`)
  for (const d of data) {
    assert.ok(d.length > 0, `${file}: пустой pathData`)
    assert.match(d, /^M /, `${file}: путь не с M`)
    assert.doesNotMatch(d, /NaN|undefined/, `${file}: мусор в pathData`)
  }
  assert.equal((xml.match(/<path\b/g) ?? []).length, data.length, `${file}: <path> без pathData`)
}

for (const name of CORE) {
  for (const variant of VARIANTS) {
    const file = `ic_${name}${variant}.xml`
    test(`${file} есть и валиден`, () => {
      assert.ok(existsSync(new URL(file, dir)), `нет файла ${file}`)
      assertValidVector(file)
    })
  }
}

test('знаки сервисов и логотип Sonar на месте', () => {
  for (const name of ['soundcloud', 'youtube_music', 'vk', 'spotify', 'yandex_music', 'logo']) {
    for (const variant of VARIANTS) assertValidVector(`ic_${name}${variant}.xml`)
  }
})

test('имена snake_case: sortLines → ic_sort_lines', () => {
  assertValidVector('ic_sort_lines.xml')
  assertValidVector('ic_sort_lines_fill.xml')
})

test('у каждой иконки есть пара line и fill, имена — допустимые ресурсы Android', () => {
  const files = readdirSync(dir).filter((f) => /^ic_.*\.xml$/.test(f))
  assert.ok(files.length >= 100, `иконок слишком мало: ${files.length}`)
  for (const f of files) {
    assert.match(f, /^[a-z][a-z0-9_]*\.xml$/, `${f}: недопустимое имя ресурса`)
    const pair = f.endsWith('_fill.xml') ? f.replace('_fill.xml', '.xml') : f.replace('.xml', '_fill.xml')
    assert.ok(files.includes(pair), `${f}: нет пары ${pair}`)
  }
})

test('логотип Sonar заливается even-odd (в знаке есть вырезы)', () => {
  assert.match(read('ic_logo.xml'), /android:fillType="evenOdd"/)
})

/** Литерал `const MAP = { … }` из текста генератора → объект (повторы ключей — как в JS: побеждает последний). */
function extractMap(path) {
  const src = readFileSync(new URL(path, import.meta.url), 'utf8')
  const match = src.match(/^const MAP = (\{[\s\S]*?^\})/m)
  assert.ok(match, `${path}: не нашёл литерал const MAP = { … }`)
  return new Function(`return ${match[1]}`)()
}

// iOS-генератор пишет файлы при импорте — не импортируем, сверяем литерал из текста.
// У windows/scripts/gen-icons.mjs свой MAP с другим набором имён — его не сверяем.
test('MAP Android совпадает с MAP iOS (ключи и значения)', () => {
  const android = extractMap('./gen-icons.mjs')
  const ios = extractMap('../../ios/scripts/gen-icons.mjs')
  assert.ok(Object.keys(android).length > 100, 'MAP Android подозрительно мал')
  assert.deepEqual(android, ios)
})
