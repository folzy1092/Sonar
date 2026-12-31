import { describe, expect, it } from 'vitest'
import { acceptSnapshot, anchorPosition, applyOp, can, mainRole, movedPos, newRoom, roomLimit, rolesOf, START_DELAY_MS, type Room, type RoomOp } from './room-core'

const m = (username: string) => ({ username, display_name: null, avatar_url: null })

function room(): Room {
  let r = newRoom('r1', m('host'), ['sc:1', 'ym:2', 'sc:3'], 1000)
  for (const u of ['dj', 'ann']) r = ok(applyOp(r, u, { type: 'join', member: m(u) }, 1000))
  return ok(applyOp(r, 'host', { type: 'dj.set', username: 'dj', on: true }, 1000))
}

function ok(res: ReturnType<typeof applyOp>): Room {
  if (!res.ok) throw new Error(res.error)
  return res.room
}

const err = (r: Room, by: string, op: RoomOp, now = 2000) => {
  const res = applyOp(r, by, op, now)
  return res.ok ? 'ok' : res.error
}

describe('комната: роли', () => {
  it('хост — он же лидер, диджей, остальные — слушатели, чужой — никто', () => {
    const r = room()
    expect(rolesOf(r, 'host')).toEqual(['host', 'leader'])
    expect(mainRole(r, 'dj')).toBe('dj')
    expect(mainRole(r, 'ann')).toBe('listener')
    expect(rolesOf(r, 'stranger')).toEqual([])
  })

  it('права: пульт — у лидера, очередь — у хоста/лидера/диджеев, закрыть — только хост', () => {
    const r = room()
    expect(can(r, 'host', 'play')).toBe(true)
    expect(can(r, 'dj', 'play')).toBe(false)
    expect(can(r, 'dj', 'queue.add')).toBe(true)
    expect(can(r, 'ann', 'queue.add')).toBe(false)
    expect(can(r, 'ann', 'suggest')).toBe(true)
    expect(can(r, 'dj', 'close')).toBe(false)
    expect(can(r, 'stranger', 'suggest')).toBe(false)
  })

  it('открывается на паузе, rev растёт только на принятых операциях', () => {
    const r = room()
    expect(r.playing).toBe(false)
    const rev = r.rev
    expect(err(r, 'ann', { type: 'play' })).toBe('forbidden')
    const played = ok(applyOp(r, 'host', { type: 'play' }, 2000))
    expect(played.rev).toBe(rev + 1)
    expect(err(played, 'host', { type: 'play' })).toBe('noop')
  })

  it('при передаче пульта пауза остаётся у хоста, позиция не прыгает', () => {
    const r = ok(applyOp(room(), 'host', { type: 'play', position_ms: 10_000 }, 2000))
    const passed = ok(applyOp(r, 'host', { type: 'leader.set', username: 'ann' }, 5000))
    expect(passed.leader).toBe('ann')
    expect(anchorPosition(passed, 5000)).toBe(13_000)
    expect(can(passed, 'ann', 'pause')).toBe(false)
    expect(can(passed, 'host', 'pause')).toBe(true)
    // хост всё равно раздаёт роли
    expect(can(passed, 'host', 'leader.set')).toBe(true)
    expect(err(passed, 'host', { type: 'leader.set', username: 'nope' })).toBe('no_user')
  })

  it('ушёл лидер — пульт у хоста; ушёл хост — комната закрыта', () => {
    const r = ok(applyOp(room(), 'host', { type: 'leader.set', username: 'dj' }, 2000))
    const left = ok(applyOp(r, 'dj', { type: 'leave' }, 3000))
    expect(left.leader).toBe('host')
    expect(left.djs).toEqual([])
    const closed = ok(applyOp(left, 'host', { type: 'leave' }, 3000))
    expect(closed.closed).toBe(true)
    expect(err(closed, 'ann', { type: 'suggest', ref: 'sc:9' })).toBe('closed')
  })

  it('бесплатно — 4 участника, с Sonar Deep у хоста — 8', () => {
    let r = room()
    r = ok(applyOp(r, 'n4', { type: 'join', member: m('n4') }, 1))
    expect(applyOp(r, 'n5', { type: 'join', member: m('n5') }, 1)).toEqual({ ok: false, error: 'full' })
    expect(applyOp(r, 'n5', { type: 'join', member: m('n5') }, 1, roomLimit(true)).ok).toBe(true)
    expect([roomLimit(false), roomLimit(true)]).toEqual([4, 8])
  })

  it('лимит участников и повторный вход', () => {
    let r = room()
    expect(err(r, 'ann', { type: 'join', member: m('ann') })).toBe('noop')
    expect(err(r, 'x', { type: 'join', member: m('y') })).toBe('forbidden')
    r = ok(applyOp(r, 'n4', { type: 'join', member: m('n4') }, 1, 4))
    expect(applyOp(r, 'n5', { type: 'join', member: m('n5') }, 1, 4)).toEqual({ ok: false, error: 'full' })
  })
})

describe('комната: воспроизведение и очередь', () => {
  it('пауза фиксирует позицию, play продолжает с неё', () => {
    let r = ok(applyOp(room(), 'host', { type: 'play', position_ms: 0 }, 1000))
    expect(anchorPosition(r, 4000)).toBe(3000)
    r = ok(applyOp(r, 'host', { type: 'pause', position_ms: 3000 }, 4000))
    expect(anchorPosition(r, 9000)).toBe(3000)
    r = ok(applyOp(r, 'host', { type: 'play' }, 9000))
    expect(anchorPosition(r, 10_000)).toBe(4000)
  })

  it('следующий трек стартует у всех через задержку прогрева', () => {
    const r = ok(applyOp(ok(applyOp(room(), 'host', { type: 'play' }, 1000)), 'host', { type: 'next' }, 5000))
    expect(r.pos).toBe(1)
    expect(r.anchor).toEqual({ server_ts_ms: 5000 + START_DELAY_MS, position_ms: 0 })
    expect(anchorPosition(r, 5000)).toBe(0)
    expect(anchorPosition(r, 5000 + START_DELAY_MS + 200)).toBe(200)
  })

  it('«назад» дальше 3 с — в начало трека, иначе — предыдущий; за краем — bad_index', () => {
    let r = ok(applyOp(room(), 'host', { type: 'jump', index: 2 }, 0))
    r = ok(applyOp(r, 'host', { type: 'seek', position_ms: 60_000 }, 1000))
    const restart = ok(applyOp(r, 'host', { type: 'prev' }, 1000))
    expect([restart.pos, restart.anchor.position_ms]).toEqual([2, 0])
    expect(ok(applyOp(restart, 'host', { type: 'prev' }, 1000)).pos).toBe(1)
    expect(err(r, 'host', { type: 'next' })).toBe('bad_index')
  })

  it('диджей добавляет с подписью, играющий трек убрать нельзя, перестановка держит играющий', () => {
    let r = ok(applyOp(room(), 'host', { type: 'jump', index: 1 }, 0))
    r = ok(applyOp(r, 'dj', { type: 'queue.add', ref: 'sc:9' }, 0))
    expect(r.queue.at(-1)).toEqual({ ref: 'sc:9', added_by: 'dj', entry_id: 'r' + r.rev })
    expect(err(r, 'dj', { type: 'queue.remove', index: 1 })).toBe('bad_index')
    r = ok(applyOp(r, 'dj', { type: 'queue.remove', index: 0 }, 0))
    expect([r.queue[r.pos].ref, r.pos]).toEqual(['ym:2', 0])
    r = ok(applyOp(r, 'dj', { type: 'queue.move', from: 2, to: 0 }, 0))
    expect(r.queue.map((i) => i.ref)).toEqual(['sc:9', 'ym:2', 'sc:3'])
    expect(r.queue[r.pos].ref).toBe('ym:2')
  })

  it('movedPos: все случаи', () => {
    expect(movedPos(2, 2, 0)).toBe(0)
    expect(movedPos(2, 0, 3)).toBe(1)
    expect(movedPos(2, 4, 1)).toBe(3)
    expect(movedPos(2, 3, 4)).toBe(2)
  })

  it('suggest ничего не меняет, close — только хост', () => {
    const r = room()
    expect(err(r, 'ann', { type: 'suggest', ref: 'sc:7' })).toBe('noop')
    expect(err(r, 'dj', { type: 'close' })).toBe('forbidden')
    expect(ok(applyOp(r, 'host', { type: 'close' }, 0)).closed).toBe(true)
  })

  it('снимок с сервера принимается только новее', () => {
    const r = room()
    const newer = { ...r, rev: r.rev + 1, pos: 2 }
    expect(acceptSnapshot(r, newer)).toBe(newer)
    expect(acceptSnapshot(newer, r)).toBe(newer)
    expect(acceptSnapshot(null, r)).toBe(r)
    expect(acceptSnapshot(r, { ...r, id: 'other', rev: 0 }).id).toBe('other')
  })
})

describe('перенос и очистка очереди', () => {
  it('1000 вхождений сохраняют порядок, идентификаторы и предел при добавлении', () => {
    const r = room()
    r.queue = Array.from({ length: 999 }, (_, i) => ({ ref: 'sc:1', entry_id: 'q' + i, added_by: 'host' }))
    r.pos = 36
    const full = ok(applyOp(r, 'dj', { type: 'queue.add', ref: 'sc:1' }, 0))
    expect(full.queue).toHaveLength(1000)
    expect(new Set(full.queue.map(q => q.entry_id)).size).toBe(1000)
    expect(err(full, 'host', { type: 'queue.add', ref: 'sc:1' })).toBe('full')
    const moved = ok(applyOp(full, 'host', { type: 'queue.move', from: 36, to: 0 }, 0))
    expect(moved.pos).toBe(0)
    expect(moved.queue[0].entry_id).toBe('q36')
  })

  it('очистка доступна только хосту, оставляет участников и останавливает якорь', () => {
    const r = { ...room(), playing: true, pos: 1 }
    expect(err(r, 'dj', { type: 'queue.clear' })).toBe('forbidden')
    const empty = ok(applyOp(r, 'host', { type: 'queue.clear' }, 1500))
    expect(empty).toEqual({ ...r, playing: false, queue: [], pos: 0, rev: r.rev + 1,
      anchor: { server_ts_ms: 1500, position_ms: 0 } })
    expect(err(empty, 'host', { type: 'queue.clear' })).toBe('noop')
  })
})

describe('общий пульт и скорость', () => {
  it('хост сохраняет управление, у ведущего нет прав на роли и скорость без явного DJ', () => {
    const r = ok(applyOp(room(), 'host', { type: 'leader.set', username: 'ann' }, 1100))
    for (const op of ['seek', 'jump', 'next', 'prev'] as const) {
      expect(can(r, 'host', op)).toBe(true)
      expect(can(r, 'ann', op)).toBe(true)
      expect(can(r, 'dj', op)).toBe(false)
    }
    for (const op of ['leader.set', 'dj.set', 'pause', 'play', 'queue.clear'] as const) {
      expect(can(r, 'host', op)).toBe(true)
      expect(can(r, 'ann', op)).toBe(false)
      expect(can(r, 'dj', op)).toBe(false)
    }
    expect(can(r, 'ann', 'speed.set')).toBe(false)
    expect(can(r, 'dj', 'speed.set')).toBe(true)
    const granted = ok(applyOp(r, 'host', {type:'dj.set', username:'ann', on:true}, 1300))
    expect(can(granted, 'ann', 'speed.set')).toBe(true)
    expect(can({...granted, speed: undefined}, 'host', 'speed.set')).toBe(false)
  })

  it('скорость на паузе, подхват на ходу и расчёт паузы от якоря', () => {
    const r = room()
    expect(r.speed).toBe(1)
    const fast = ok(applyOp(r, 'dj', {type:'speed.set', speed:1.25}, 2000))
    expect(fast.playing).toBe(false)
    const live = ok(applyOp(fast, 'host', {type:'play'}, 3000))
    expect(err(live, 'host', {type:'play', position_ms:5}, 4000)).toBe('noop')
    expect(anchorPosition(live, 3002)).toBe(3)
    const fast2 = ok(applyOp(live, 'host', {type:'speed.set', speed:1.75}, 13000))
    expect(fast2.anchor).toEqual({server_ts_ms:13000, position_ms:12500})
    const paused = ok(applyOp(fast2, 'host', {type:'pause',position_ms:2}, 15000))
    expect(anchorPosition(paused, 18000)).toBe(16000)
    expect(anchorPosition({...live, speed:undefined},13000)).toBe(10000)
  })

  it('передача и возврат пульта и смена скорости не ускоряют назначенный старт', () => {
    const live = ok(applyOp(room(), 'host', {type:'play'}, 1000))
    const ready = ok(applyOp(live, 'host', {type:'next'}, 1200))
    const handed = ok(applyOp(ready, 'host', {type:'leader.set',username:'ann'}, 1300))
    const fast = ok(applyOp(handed, 'dj', {type:'speed.set', speed:1.25},1400))
    const returned = ok(applyOp(fast, 'ann', {type:'leave'},1500))
    for (const r of [handed, fast, returned]) expect(r.anchor).toEqual(ready.anchor)
    expect(anchorPosition(returned, 1200 + START_DELAY_MS + 1000)).toBe(1250)
  })

  it.each([0, 0.49, 2.01, NaN, Infinity, 1.234])('отклоняет %s', (speed) => {
    expect(err(room(), 'host', {type:'speed.set', speed})).toBe('bad_speed')
  })
})

describe('голоса, готовность и отдельная правка очереди', () => {
  const enabled = (): Room => {
    const r = room()
    return { ...r, members: r.members.map(member => ({ ...member, vote_entry: null, next_ready: null, queue_editor: false })) }
  }
  const guest = (r: Room) => r.members.find(member => member.username === 'ann')!

  it('Q04 один голос переходит к другому вхождению и уходит вместе с участником', () => {
    const start = enabled()
    const vote = { type: 'queue.vote', entry_id: 'q1', on: true } as const
    expect(err(start, 'ann', { ...vote, entry_id: 'q0' })).toBe('bad_index')
    const a = ok(applyOp(start, 'ann', vote, 1000))
    expect(err(a, 'ann', vote)).toBe('noop')
    const b = ok(applyOp(a, 'ann', { ...vote, entry_id: 'q2' }, 1000))
    expect(b.queue).toEqual(start.queue)
    expect(guest(b).vote_entry).toBe('q2')
    expect(err(b, 'ann', { ...vote, on: false })).toBe('noop')
    const left = ok(applyOp(b, 'ann', { type: 'leave' }, 1000))
    const again = ok(applyOp(left, 'ann', { type: 'join', member: guest(b) }, 1000))
    expect(guest(again).vote_entry).toBeNull()
    const removed = ok(applyOp(b, 'dj', { type: 'queue.remove', index: 2 }, 1000))
    expect(guest(removed).vote_entry).toBeNull()
  })

  it('Q05 отказ не ставит на паузу, смена следующей композиции сбрасывает ответ', () => {
    const start = ok(applyOp(enabled(), 'host', { type: 'play' }, 1000))
    const decline = { type: 'queue.ready', entry_id: 'q1', ready: false } as const
    expect(err(start, 'ann', { ...decline, entry_id: 'q2' })).toBe('bad_index')
    const declined = ok(applyOp(start, 'ann', decline, 1200))
    expect(guest(declined).next_ready).toBe(false)
    expect(declined.playing).toBe(true)
    expect(declined.anchor).toEqual(start.anchor)
    const vote = ok(applyOp(declined, 'ann', { type: 'queue.vote', entry_id: 'q2', on: true }, 1250))
    const moved = ok(applyOp(vote, 'host', { type: 'queue.move', from: 2, to: 1 }, 1300))
    expect(guest(moved).next_ready).toBeNull()
    expect(guest(moved).vote_entry).toBe('q2')
    expect(guest(ok(applyOp(moved, 'host', { type: 'next' }, 1400))).vote_entry).toBeNull()
  })

  it('Q06 редактор не получает пульт, скорость и доступ к общей очистке', () => {
    const start = enabled()
    const grant = { type: 'queue.editor.set', username: 'ann', on: true } as const
    expect(err(start, 'dj', grant)).toBe('forbidden')
    const edited = ok(applyOp(start, 'host', grant, 1000))
    expect(can(edited, 'ann', 'queue.add')).toBe(true)
    for (const kind of ['pause', 'next', 'speed.set', 'queue.clear', 'queue.editor.set'] as const) expect(can(edited, 'ann', kind)).toBe(false)
    const revoked = ok(applyOp(edited, 'host', { ...grant, on: false }, 1500))
    expect(can(revoked, 'ann', 'queue.move')).toBe(false)
    expect(guest(start).queue_editor).toBe(false)
  })

  it('прежний снимок без новых полей допускает только прежние команды', () => {
    const legacy = { ...room(), members: ['host', 'ann'].map(m) }
    expect(can(legacy, 'host', 'queue.editor.set')).toBe(false)
    expect(can(legacy, 'ann', 'queue.ready')).toBe(false)
    expect(can(legacy, 'ann', 'queue.vote')).toBe(false)
    expect(can(legacy, 'ann', 'suggest')).toBe(true)
  })
})

it('назначенный лидер возвращает пульт только хосту, не меняя точку воспроизведения', () => {
  const started = ok(applyOp(room(), 'host', {type:'play', position_ms:10000}, 2000))
  const handed = ok(applyOp(started, 'host', {type:'leader.set', username:'ann'}, 5000))
  expect(err(handed, 'ann', {type:'leader.set', username:'dj'})).toBe('forbidden')
  expect(err(handed, 'ann', {type:'leader.set', username:'ann'})).toBe('forbidden')
  expect(err(handed, 'dj', {type:'leader.set', username:'host'})).toBe('forbidden')
  expect(err(handed, 'stranger', {type:'leader.set', username:'host'})).toBe('not_member')
  const returned = ok(applyOp(handed, 'ann', {type:'leader.set', username:'host'}, 6500))
  expect(returned).toMatchObject({leader:'host', playing:true, rev:handed.rev+1,
    anchor:{server_ts_ms:6500,position_ms:14500}})
  expect(returned.queue).toEqual(handed.queue)
  expect(returned.djs).toEqual(handed.djs)
  expect(err(returned, 'ann', {type:'leader.set', username:'host'})).toBe('forbidden')
  expect(can(handed, 'host', 'speed.set')).toBe(true)
  expect(can(handed, 'dj', 'speed.set')).toBe(true)
  expect(can(handed, 'ann', 'speed.set')).toBe(false)
  expect(err(handed, 'ann', {type:'dj.set', username:'ann', on:true})).toBe('forbidden')
})
