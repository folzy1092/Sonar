import { describe, expect, it, vi } from 'vitest'
import { calendar, DAY, dayIn, monthOf, period, readHistory, SESSION_GAP, timeline, type Listen } from './listening-history'

function entry(id: number, start: number, ms = 60_000, ref = 'sc:' + id, artist = 'A'): Listen {
  return { id, ref, artist, title: 'Трек', artists:[], played_at:start, listened_ms:ms }
}

describe('Сессии и местная полночь', () => {
  it('объединяет одновременные деки и считает ровно 30 минут от последнего конца', () => {
    const t = 50_000
    const data = timeline([entry(3,t+80_000),entry(2,t+10_000),entry(1,t,100_000),
      entry(4,t+140_000+SESSION_GAP-1), entry(5,t+200_000+2*SESSION_GAP-1)],'UTC')
    const sessions = data.days.get(0)!
    expect(sessions).toHaveLength(2)
    expect(sessions[0].ms).toBe(200_000)
    expect(sessions[0].segments.map(s => s.overlap)).toEqual([false,true,true,false])
    expect(sessions[1].ms).toBe(60_000)
  })
  it('длительность делит в полночь, число прослушиваний остаётся за днём начала', () => {
    const data = timeline([entry(1,DAY-45_000)],'UTC')
    expect(period(data,0,1)).toMatchObject({ count:1,ms:45_000 })
    expect(period(data,1,1)).toMatchObject({ count:0,ms:15_000 })
    expect(period(data,1,2)).toMatchObject({ count:1,ms:60_000 })
  })
  it.each([['2026-03-08T05:00:00Z',23],['2026-11-01T04:00:00Z',25]] as const)('местный день Нью-Йорка %s', (stamp,hours) => {
    const start = Date.parse(stamp)
    const data = timeline([entry(1,start,26 * 3600_000)],'America/New_York')
    expect([...data.days.values()].map(s=>s[0].ms)).toEqual([hours*3600_000,(26-hours)*3600_000])
  })
  it('при смене часового пояса переносит прослушивание на другой день', () => {
    const start = Date.parse('2024-02-29T22:00:00Z')
    expect(dayIn('Europe/Kyiv')(start)).toBe(dayIn('UTC')(start)+1)
    expect(calendar(dayIn('UTC')(start)).days).toHaveLength(29)
    expect(monthOf(dayIn('UTC')(start),1)).toBe(dayIn('Europe/Kyiv')(start))
  })
})

describe('Сравнение и возвращения', () => {
  it('не придумывает историю для пустых периодов', () => {
    expect(period(timeline([], 'UTC'),0,7)).toMatchObject({ count:0,repeats:0,diversity:null,returns:[] })
  })
  it('считает после первого, по списку артистов, с границей ровно 30 местных дней', () => {
    const a=entry(1, DAY-10_000,5_000,'a')
    const b={ ...entry(4,31*DAY,60_000,'b'), artists:[' A ', 'B', 'b'] }
    const data=timeline([a,entry(2,30*DAY,10_000,'a'),entry(3,31*DAY+10_000,5_000,'a'),b,
      entry(5,33*DAY,5_000,'b')], 'UTC')
    const now=period(data,33,7)
    expect(now).toMatchObject({ count:4,repeats:2,diversity:50,newArtists:1 })
    expect(now.returns.map(e=>e.row.ref)).toEqual(['a'])
    expect(period(data,26,7).count).toBe(0)
  })
  it.each([7,30,90])('выборки за %i дней не пересекаются', length => {
    const end=200
    const data=timeline([entry(1,(end-length)*DAY),entry(2,(end-length+1)*DAY)],'UTC')
    expect(period(data,end,length).entries[0].row.id).toBe(2)
    expect(period(data,end-length,length).entries[0].row.id).toBe(1)
  })
})

it('останавливает старый ответ при смене аккаунта и отклоняет зацикленный курсор',async()=>{
  let current=true
  const page={rows:[entry(1,0)],through:2,more:true}
  const read=vi.fn(async()=>{ current=false; return page })
  expect(await readHistory(read,()=>current)).toBeNull()
  expect(read).toHaveBeenCalledOnce()
  await expect(readHistory(async()=>page,()=>true)).rejects.toThrow('history_cursor')
  expect(await readHistory(async(after,through)=>after ? {rows:[entry(through!,1)],through:through!,more:false} : page,()=>true))
    .toHaveLength(2)
})
