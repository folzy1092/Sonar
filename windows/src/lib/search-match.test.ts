import { describe, expect, it } from 'vitest'
import { searchOffline, searchOfflineAsync, uniqueByRef } from './offline-core'
import { orderMatches, trackFields } from './search-match'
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

describe('Большая медиатека', () => {
  it('прерывает вычисление при смене запроса даже в середине списка', async () => {
    let current = true, yields = 0
    const data = Array.from({length: 10000}, (_, i) => tr('sc:'+i,'Берег '+i))
    const answer = await searchOfflineAsync(data, 'бере', 20, () => current, async () => {
      yields++
      current = false
    })
    expect(answer).toBeUndefined()
    expect(yields).toBe(1)
  })
  // Время каждого запроса измеряется отдельно. На Intel все 13 сравнений вместе
  // могли выйти за предел одного теста, хотя поиск по каждому из них завершался.
  describe('сохраняет сортировку, неодинаковые дубли, лимит и последнюю точную запись', () => {
    const source = ['Аврора','Аврора!','Авроар','А','…а…','A','!Ё','ё','Ёж','12','Avrora','Север','Ветер','Море','']
    const data = Array.from({length: 11071}, (_, i) =>
      tr('sc:' + (i % 39), source[i%source.length], source[i%7], source[i%11]))
    data.push(tr('sc:11111','Северный ветер'))
    it.each(['Северный ветер','авроар','!','а','ё','е','A','12','Avrora','fdhjhf','ветер','се','море'])('«%s»', async q => {
      const expected = uniqueByRef(orderMatches(data,q,trackFields,true)).slice(0,17)
      expect(searchOffline(data,q,17)).toEqual(expected)
      expect(await searchOfflineAsync(data,q,17,()=>true,async()=>{})).toEqual(expected)
    })
  })
  it('одна буква учитывает знаки, ё и точный порядок', () => {
    const data = [tr('1','Ёж'),tr('2','Фонарь','ё'),tr('3','…Е!'),tr('4','🕯е'),tr('5','Это','Тьма')]
    expect(searchOffline(data,'е',10).map(t=>t.ref)).toEqual(['3','4','2','1'])
  })
})
