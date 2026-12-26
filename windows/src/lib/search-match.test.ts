import { describe, expect, it } from 'vitest'
import { searchOffline } from './offline-core'
import { suggest } from './autocomplete'

const tr = (ref: string, title: string, artist = 'Синтетика', album = '') => ({ ref, title, artist, album: { title: album } })
const pool = [tr('live', 'Аврора (Live)'), tr('alt', 'Avrora'), tr('title', 'Аврора'), tr('uk', 'Привіт'),
  tr('en', 'Hello'), tr('artist', 'Фонарь', 'Аврора'), tr('album', 'Апрель', 'Север', 'Дорога в ночь')]

describe('K06 • локальная библиотека', () => {
  it('точное название раньше версии и совпадения по исполнителю, даже при лимите', () => {
    expect(searchOffline(pool, 'аврора', 1)[0]?.ref).toBe('title')
    expect(searchOffline(pool, 'avrora', 1)[0]?.ref).toBe('alt')
  })
  it.each(['авроар', 'авроа', 'авррора', 'аврораа', 'аврона', 'fdhjhf'])('находит «Аврора» по «%s»', q => {
    expect(searchOffline(pool, q, 8).map(t => t.ref)).toContain('title')
  })
  it.each([['руддщ', 'en'], ['ghbdsn', 'uk'], ['privit', 'uk'], ['pryvit', 'uk'], ['sever doroga', 'album']])(
    'другая раскладка и транслит «%s»', (q, ref) => {
      expect(searchOffline(pool, q, 8).map(t => t.ref)).toContain(ref)
    })
  it('обратное направление и сложные сочетания букв', () => {
    expect(searchOffline([tr('1','Schastye')], 'Счастье', 1)).toHaveLength(1)
    expect(searchOffline([tr('1','Жёлтый дождь')], 'zheltyy dozhd', 1)).toHaveLength(1)
  })
  it('не исправляет короткие слова и числовые версии', () => {
    expect(searchOffline([tr('1','Дом')], 'дым', 8)).toEqual([])
    expect(searchOffline([tr('1','Аврора 2023')], 'Аврора 2024', 8)).toEqual([])
    expect(searchOffline(pool, '!!!', 8)).toEqual([])
  })
  it('помечает замену текста в подсказке и не подменяет уже набранное точное имя', () => {
    expect(suggest(['Аврора'], 'авроар')).toEqual({ full:'Аврора', tail:'', relayout:true })
    expect(suggest(['Аврора'], 'avrora')?.full).toBe('Аврора')
    expect(suggest(['Аврора живьём', 'Аврора'], 'аврора')).toBeNull()
  })
})

it('точное название в хвосте 10 000 результатов доступно с лимитом 20', () => {
  const large = Array.from({ length: 10_000 }, (_, i) => tr(String(i), 'Северный берег ' + i))
  large.push(tr('exact', 'Северный берег'))
  expect(searchOffline(large, 'Северный берег', 20)[0]?.ref).toBe('exact')
})
