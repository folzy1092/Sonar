import { it, expect } from 'vitest'
import type { Repeat, Track } from '../lib/api'
import { dropUpcoming, enqueue, insertBatch, upcomingIndex, makeOrder, nextPos, nextRepeat, prevPos, queueExtra, restoreQueue } from './queue'
import { queueView } from './queue-view'
import { buildSnapshot, parseSnapshot } from './snapshot'

function song(ref: string, id: number) {
  return { ref, title: String(id), artist: 'Test', duration_ms: 90000 } as Track
}

it('впереди два X, при выключении похожих остаётся поставленный вручную X', () => {
  const tracks = [song('a',0),song('x',1),song('x',2)]
  const order = [0,2,1]
  const args = { tracks, order, pos: 0, ids: [0,1,2], autoRefs: new Set(['x']), autoIndices: new Set([1]) }
  const view = queueView(args)
  expect(view.own.map(row => row.id)).toEqual([2])
  expect(view.auto.map(row => row.id)).toEqual([1])
  const saved = queueExtra(order, args.autoRefs, tracks, args.autoIndices)
  const replay = restoreQueue(tracks, ['a','x','x'], 0, false, JSON.parse(JSON.stringify(saved)))
  const left = dropUpcoming(tracks, replay.order, 0, t => replay.autoIndices.has(tracks.indexOf(t)))
  expect(left.tracks.map(t => t.title)).toEqual(['0','2'])
})

it('у старого состояния не угадываем происхождение дублей, у запоздалого сверяем ref', () => {
  const refs = ['x','a','x','b']
  const tracks = refs.map(song)
  expect([...restoreQueue(tracks,refs,1,false,{ order:[0,1,2,3], auto:['x','b'] }).autoIndices]).toEqual([3])
  const saved = queueExtra([1,0,2,3], ['x','b'], tracks, new Set([2,3]))
  const reduced = restoreQueue([tracks[0],tracks[2],tracks[3]], refs, 2, true, saved)
  expect([...reduced.autoIndices]).toEqual([1,2])
  const other = ['x','a','c','b']
  expect([...restoreQueue(other.map(song),other,1,true,saved).autoIndices]).toEqual([3])
})

it('в снимке после ограничения окна отмечено ровно нужное вхождение', () => {
  const tracks = Array.from({length:2100}, (_,i) => song('x',i))
  const body = buildSnapshot({ account:'a', seq:3, savedAt:2, tracks, order:tracks.map((_,i) => i),
    pos:2050, positionMs:9000, shuffle:false, repeat:'off', context:null, contextTitle:null,
    autoRefs:[], autoIndices:new Set([5,2051]), manualIndices:new Set([2052]) })
  expect(parseSnapshot(JSON.stringify(body),'a')?.auto_indices).toEqual([1951])
  expect(parseSnapshot(JSON.stringify(body),'a')?.manual_indices).toEqual([1952])
  expect(parseSnapshot(JSON.stringify({...body,manual_indices:[1951]}),'a')).toBeNull()
  expect(parseSnapshot(JSON.stringify({...body,auto_indices:[-1]}),'a')).toBeNull()
  expect(parseSnapshot(JSON.stringify({...body,auto_indices:[1,1]}),'a')).toBeNull()
  expect(parseSnapshot(JSON.stringify({...body,auto_indices:[2000]}),'a')).toBeNull()
})

// Эталон хранит очередь сразу в порядке игры с уникальным номером на каждую вставку.
// Рабочий код хранит список и отдельную перестановку. При расхождении печатается первый неверный шаг.
it('10 000 последовательностей по 32 команды с дублями и повторным восстановлением', () => {
  for (let seed = 1; seed <= 10000; seed++) {
    let state = seed, serial = 4
    const random = () => ((state = (Math.imul(state,1664525)+1013904223) >>> 0) / 4294967296)
    let tracks = ['x','a','x','b'].map(song)
    let order = [0,1,2,3], pos = seed%4, repeat: Repeat = 'off'
    let model = tracks.slice(), current = model[pos], mode = 0
    const trace: number[] = []
    for (let step = 0; step < 32; step++) {
      const command = Math.floor(random()*10)
      trace.push(command)
      const at = model.indexOf(current)
      if (command < 2) {
        const t = song(random() < .7 ? 'x' : 'a', serial++)
        model.splice(command ? at+1 : model.length,0,t)
        order = enqueue(order,pos,tracks.length,command===1)
        tracks.push(t)
      } else if (command === 2) {
        const victim = model[at+1+Math.floor(random()*(model.length-at-1))]
        model = model.filter(t => t !== victim)
        ;({tracks,order} = dropUpcoming(tracks,order,pos,t=>t===victim))
      } else if (command === 3) {
        const q = restoreQueue(tracks,tracks.map(t=>t.ref),order[pos],true,queueExtra(order,[]),random)
        order = q.order
        pos = q.pos
      } else if (command === 4) {
        repeat = nextRepeat(repeat)
        mode = (mode+1)%3
      } else if (command === 5) {
        current = model[at-1] ?? current
        pos = prevPos(pos,order.length,repeat)
      } else if (command < 8) {
        const manual = command === 6
        if (manual || mode !== 2) current = model[at+1] ?? (mode ? model[0] : current)
        pos = nextPos(pos,order.length,repeat,manual) ?? pos
      } else if (command === 8) {
        const shuffled = makeOrder(tracks.length, order[pos], true, random)
        const rows = shuffled.map(i=>tracks[i])
        if (rows[0] !== current || new Set(rows).size !== model.length || !model.every(t => rows.includes(t)))
          throw new Error('shuffle seed='+seed+' '+trace.join(','))
        model = rows
        order = shuffled
        pos = 0
      } else {
        model = model.filter((t,i)=> i<=at+1 || t.ref!=='x')
        ;({tracks,order} = dropUpcoming(tracks,order,pos,t=>t.ref==='x',1))
      }
      if (order.length!==model.length || model.some((t,i)=>tracks[order[i]]!==t) || tracks[order[pos]]!==current)
        throw new Error('seed='+seed+' '+trace.join(','))
    }
  }
},30000)

it('10 000 ручных записей между текущей и похожей, удаление после перехода', () => {
  const order = insertBatch([1,0],1,2,10000)
  expect(order).toEqual([1, ...Array.from({length:10000},(_,i)=>i+2), 0])
  expect(upcomingIndex([0,2,1], 1, [11,12,13], 12)).toBe(1)
  expect(upcomingIndex([0,2,1], 1, [11,12,13], 13)).toBeUndefined()
  expect(upcomingIndex([0,2,1], 1, [11,12,13], 42)).toBeUndefined()
})

it('после shuffle только хвост состоит из рекомендаций, ручная строка не под тумблером', () => {
  const tracks = ['a','x','x','b'].map(song)
  const order = [0,1,2,3]
  const extra = queueExtra(order, ['b'], tracks, new Set([1,3]), new Set([2]))
  const restored = restoreQueue(tracks,tracks.map(t => t.ref),0,true,extra)
  const view = queueView({ tracks, ids:[11,12,13,14], ...restored })
  expect(view.own.map(e=>e.id)).toEqual([12,13])
  expect(view.own.map(e=>e.manual)).toEqual([false,true])
  expect(view.auto.map(e=>e.id)).toEqual([14])
})
