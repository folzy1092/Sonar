import test from 'node:test'
import assert from 'node:assert/strict'
import { rows } from './library.mjs'
for (const size of [100, 10000, 100000]) test('Библиотека ' + size, () => {
  let count = 0, repeats = 0, empty = 0, long = 0, emoji = 0
  const refs = new Set(), services = new Set()
  const second = rows(size)
  for (const item of rows(size)) {
    assert.deepEqual(item, second.next().value)
    const { title, artist, ref } = item.track
    assert.equal(item.id, 'item-' + count)
    assert.equal(item.position, ++count)
    services.add(ref.split(':')[0])
    if (refs.has(ref)) repeats++
    refs.add(ref)
    if (!artist || !title) empty++
    if (title.length > 240) long++
    if (/\p{Extended_Pictographic}/u.test(title)) emoji++
  }
  assert.equal(count, size)
  assert.equal(repeats, Math.floor((size - 1) / 17))
  assert.ok(empty && long && emoji && services.size === 5)
  console.log({count, repeats, empty, long, emoji})
})
test('Размеры и начальное значение', () => {
  assert.throws(() => rows(42).next())
  assert.notDeepEqual(rows(100, 1).next().value, rows(100, 2).next().value)
})
