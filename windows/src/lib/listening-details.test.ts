import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { collaborators, correction, highlights, links, listeningExport } from './listening-details'
import { DAY, period, timeline, type Listen } from './listening-history'

function play(id: number, ref: string, artists: string[], start = id * 30_000): Listen {
  return { id, ref, artists, artist:'A & B', title:'Песня ' + ref, played_at:start, listened_ms:60_000 }
}

describe('Карта музыкальных связей', () => {
  it('не восстанавливает соавторов по знакам препинания или по неполному имени', () => {
    const data = timeline([play(1,'a',[]),play(2,'b',['A & B','']),play(3,'c',['A','a '])],'UTC')
    expect(collaborators(data.entries)).toEqual([])
    expect(links([])).toEqual([])
  })
  it('показывает конкретные совместные треки без повторных прослушиваний и косвенных связей', () => {
    const data = timeline([play(1,'a',['A','B']),play(2,'a',['A','B']),play(3,'c',[' a ','C','b']),
      play(4,'d',['C','D'])],'UTC')
    const nodes = collaborators(data.entries)
    const adjacent = links(nodes,nodes.find(n => n.key === 'a'))
    expect(adjacent.map(n => [n.key,n.shared.map(row => row.ref)])).toEqual([['b',['a','c']],['c',['c']]])
    expect(links(nodes,nodes.find(n => n.key === 'd')).map(n => n.key)).toEqual(['c'])
  })
})

describe('Личные итоги', () => {
  it('учитывает пересечение и местный день, выбирает самый частый трек только за период', () => {
    const data = timeline([play(1,'a',[]),play(2,'a',[]),play(3,'b',[],DAY),play(4,'b',[],2*DAY),
      play(5,'b',[],3*DAY)],'UTC')
    const summary = highlights(data,period(data,1,2))
    expect(summary.busiest).toEqual({day:0,ms:90_000})
    expect(summary.top).toMatchObject({row:{ref:'a'},plays:2})
    expect(highlights(data,period(data,8,1))).toEqual({busiest:undefined,top:undefined})
  })
})

describe('Исправление записи', () => {
  it('передаёт ожидаемую версию и сохраняет исходную запись', () => {
    const row = { ...play(1,'a',[]), original_ms:75_000, excluded:true }
    expect(correction(row,75,false,55_000)).toEqual({ id:1,ref:'a',played_at:30_000,
      expected_ms:60_000,expected_excluded:true,listened_ms:75_000,excluded:false })
    expect(correction(row,0.001,true,55_000)?.listened_ms).toBe(1)
    expect(row).toMatchObject({original_ms:75_000,listened_ms:60_000,excluded:true})
  })
  it('отклоняет пустую или невозможную длительность', () => {
    for (const seconds of [undefined,0,-1,Infinity,NaN,90.001]) {
      expect(correction(play(1,'a',[]),seconds,true,120_000)).toBeNull()
    }
  })
})

describe('Экспорт выбранного периода', () => {
  it('S08. Совпадает с форматом телефонов при двух местных 02:30 и не округляет миллисекунды', () => {
    const expected = JSON.parse(readFileSync('../android/app/src/test/resources/sonar-s08-format.json','utf8'))
    const rows = [21000, 30123].map((listened_ms, i) => ({
      ...play(i+1,'sc:1',[],Date.UTC(2026,9,25,i,30,0,i)), listened_ms, title:'Тест «曲»', artist:'А и Б',
    }))
    const monday = Date.UTC(2026,9,19) / DAY
    const week = period(timeline(rows,'Europe/Berlin'),monday+6,7)
    const saved = listeningExport(week,'Europe/Berlin','ru',true,true,key => key)
    expect(JSON.parse(JSON.stringify(saved))).toEqual(expected)
  })
  const first = { ...play(1,'file:/private/song',['A','B'],DAY-10_000), title:'Песня', excluded:true, original_ms:80_000 }
  const span = period(timeline([first,play(2,'b',[],2*DAY)],'Europe/Berlin'),1,1)
  const exportAs = (names:boolean,times:boolean) => JSON.parse(JSON.stringify(
    listeningExport(span,'Europe/Berlin','de',names,times,key => 'de:' + key)))
  it('скрывает метаданные и точное время по умолчанию', () => {
    const file = exportAs(false,false)
    expect(file).toMatchObject({ language:'de',timeZone:'Europe/Berlin',from:'1970-01-02',through:'1970-01-02' })
    expect(file.rows).toEqual([{day:'1970-01-02',listened_ms:60_000}])
    expect(file.columns).toEqual({day:'de:Календарь',listened_ms:'de:Длительность (ms)'})
  })
  it('отдельные переключатели раскрывают только выбранные поля и не выдают пути или флаги исправления', () => {
    expect(exportAs(true,false).rows).toEqual([{day:'1970-01-02',listened_ms:60_000,title:'Песня',artist:'A & B'}])
    expect(exportAs(false,true).rows).toEqual([{day:'1970-01-02',listened_ms:60_000,started_at:'1970-01-01T23:59:50.000Z'}])
    expect(JSON.stringify(exportAs(true,true))).not.toMatch(/private|excluded|original_ms|ref|user_id/)
  })
})
