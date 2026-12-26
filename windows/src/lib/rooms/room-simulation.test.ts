// Q01. Локальная модель часов и доставки. Из приложения берём настоящий расчёт позиции,
// выбор ревизии, оценку часов и план плеера. Декодер и физический выход здесь не измеряются.
import { expect, it } from 'vitest'
import { acceptSnapshot, anchorPosition, applyOp, newRoom, ROOM_MAX_MEMBERS_DEEP, type Room, type RoomOp } from './room-core'
import { planPlayback, type LocalPlayer } from './room-playback'
import { CLOCK_SAMPLES, clockOffset, serverTime, SYNC_OK_MS } from './room-sync'

const member = (i: number) => ({ username: 'person' + i, display_name: null, avatar_url: null })
const STEP = 100
const END = 120_000

function apply(room: Room, at: number, op: RoomOp, who = room.host): Room {
  const result = applyOp(room, who, op, at, ROOM_MAX_MEMBERS_DEEP)
  if (!result.ok) throw Error(result.error)
  return result.room
}

function timeline(size: number) {
  let room = newRoom('simulation', member(0), ['sc:1'], 0)
  for (let i = 1; i < size; i++) {
    const guest = member(i)
    room = apply(room, 0, { type: 'join', member: guest }, guest.username)
  }
  const states = [{ at: 0, room }]
  const change = (at: number, op: RoomOp) => {
    room = apply(room, at, op)
    states.push({ at, room })
  }
  change(2000, { type: 'play' })
  change(20_000, { type: 'speed.set', speed: 1.25 })
  change(21_000, { type: 'speed.set', speed: 0.8 })
  change(40_000, { type: 'pause', position_ms: anchorPosition(room, 40_000) })
  change(44_000, { type: 'play' })
  change(58_000, { type: 'seek', position_ms: 62_000 })
  change(80_000, { type: 'speed.set', speed: 1 })
  return states
}

function run(states: ReturnType<typeof timeline>, guest: number, faults: boolean) {
  let seed = 4096 + guest * 67 + states[0].room.members.length
  const random = (limit: number) => {
    seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0
    return Math.floor(seed / 2 ** 32 * limit)
  }
  const ppm = faults ? (guest % 2 ? 1 : -1) * (70 + random(180)) : 0
  const clock = (at: number) => at * (1 + ppm / 1e6) + (faults ? guest * 2137 - 8000 : 0)
  const delay = () => faults ? 20 + random(180) : 0
  // Все ответы получены до применения оценки. Пинги идут отдельными сериями по пять.
  const estimate = (at: number) => clockOffset(Array.from({ length: CLOCK_SAMPLES }, (_, index) => {
    const sent = at - (CLOCK_SAMPLES - index) * 500
    const server = sent + delay()
    return { sent: clock(sent), server, received: clock(server + delay()) }
  }))

  const packets: { arrival: number; room: Room }[] = []
  let lost = 0
  // Повторное получение снимка моделируем каждые 2 с. Первый speed.set приходит позже второго.
  for (let at = 0; at <= END; at += 1000) {
    const state = states.findLast(s => s.at <= at)!
    if (at % 2000 && state.at !== at) continue
    if (faults && (at === 40_000 || (at % 20_000 !== 0 && at !== 21_000 && random(12) === 0))) {
      lost++
      continue
    }
    packets.push({ arrival: at + delay() + (faults && at === 20_000 ? 1500 : 0), room: state.room })
  }
  packets.sort((a, b) => a.arrival - b.arrival)
  let snapshot = states[0].room
  let point = 0
  let stale = 0
  let offset = estimate(0)
  let rate = 1
  const local: LocalPlayer = { ref: 'sc:1', playing: false, positionMs: 0, durationMs: 300_000 }
  const errors: number[] = []
  let peakAt = 0, peak = 0, peakRevGap = 0, deliveredMax = 0, waiting = 0
  for (let at = 0; at <= END; at += STEP) {
    if (local.playing) local.positionMs += (clock(at) - clock(at - STEP)) * rate
    if (at && at % 10_000 === 0) offset = estimate(at)
    let update = false
    while (point < packets.length && packets[point].arrival <= at) {
      const incoming = packets[point++].room
      const accepted = acceptSnapshot(snapshot, incoming)
      if (incoming.rev < snapshot.rev) {
        stale++
        expect(accepted).toBe(snapshot)
      }
      update ||= accepted !== snapshot
      snapshot = accepted
    }
    if (update || at % 1000 === 0) {
      const plan = planPlayback(snapshot, local, serverTime(clock(at), offset))
      rate = plan.rate
      local.playing = plan.play
      if (plan.seekMs !== null) local.positionMs = plan.seekMs
    }
    // Отставание считаем от актуального якоря сервера, даже пока новый снимок в пути.
    const current = states.findLast(s => s.at <= at)!.room
    const error = Math.round(Math.abs(anchorPosition(current, at) - local.positionMs))
    errors.push(error)
    if (snapshot.rev === current.rev) deliveredMax = Math.max(deliveredMax, error)
    else waiting++
    if (error > peak) {
      peak = error
      peakAt = at
      peakRevGap = current.rev - snapshot.rev
    }
  }
  const final = errors.at(-1)!
  errors.sort((a, b) => a - b)
  const percentile = (p: number) => errors[Math.ceil(p * errors.length) - 1]
  return { guest, ppm, lost, stale, count: errors.length, p50: percentile(0.5), p95: percentile(0.95), max: errors.at(-1)!, final, peakAt, peakRevGap, deliveredMax, waiting }
}

it('без задержек и дрейфа позиция плеера совпадает с позицией ведущего', () => {
  expect(run(timeline(2), 1, false).max).toBe(0)
})

it.each([2, 3, 4, 5, 6, 7, 8])('Q01 · %i слушателей с разными часами, потерями и перестановкой снимков', size => {
  const states = timeline(size)
  const guests = Array.from({ length: size - 1 }, (_, i) => run(states, i + 1, true))
  if (import.meta.env.VITE_ROOM_METRICS === '1') console.info('Q01 ' + JSON.stringify({ size, guests }))
  for (const g of guests) {
    expect(g.count).toBe(1201)
    expect(g.lost).toBeGreaterThan(0)
    expect(g.stale).toBeGreaterThan(0)
    expect(g.p50).toBeLessThanOrEqual(g.p95)
    expect(g.p95).toBeLessThanOrEqual(g.max)
    // Фиксируем пик до доставки перемотки отдельно, не вычитая его из общей ошибки.
    expect(g.peakAt).toBe(58_000)
    expect(g.peakRevGap).toBeGreaterThan(0)
    expect(g.waiting).toBeGreaterThan(0)
    expect(g.deliveredMax).toBeLessThanOrEqual(2100)
    // В конце нет перемоток. Учитываем асимметрию пинга, дрейф до следующей серии и округление.
    expect(g.final).toBeLessThan(SYNC_OK_MS + 100)
  }
})
