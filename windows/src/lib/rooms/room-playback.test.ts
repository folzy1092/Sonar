import { beforeEach, describe, expect, it, vi } from 'vitest'

const h = vi.hoisted(() => ({
  player: {
    context: null as string | null,
    contextTitle: null as string | null,
    current: null as { ref: string } | null,
    positionMs: 0,
    durationMs: 0,
    playing: false,
    resetRoom: vi.fn(() => {
      h.player.pause()
      Object.assign(h.player, {context: null, contextTitle: null, current: null})
    }),
    pause: vi.fn(),
    play: vi.fn(),
    seek: vi.fn(),
    playList: vi.fn(),
    setRoomRate: vi.fn(),
  },
}))
vi.mock('../account.svelte', () => ({ account: { sessionGeneration: 0 } }))
vi.mock('../../player/player.svelte', () => ({ player: h.player }))

import { canResync, currentRef, planPlayback } from './room-playback'
import { RoomPlayback } from './room-playback.svelte'
import { START_DELAY_MS, type Room } from './room-core'
import { isRoomContext, repeatIn, roomContext } from './room-context'

const room = (over: Partial<Room> = {}): Room => ({
  id: 'r1',
  host: 'me',
  leader: 'me',
  djs: [],
  members: [],
  queue: [
    { ref: 'sc:1', added_by: 'me' },
    { ref: 'sc:2', added_by: 'me' },
  ],
  pos: 0,
  playing: true,
  anchor: { server_ts_ms: 10_000, position_ms: 0 },
  rev: 1,
  closed: false,
  ...over,
})

describe('план плеера под комнату', () => {
  it('в плеере не тот трек — сначала загрузить', () => {
    expect(planPlayback(room(), { ref: 'sc:9', positionMs: 0, durationMs: 0, playing: true }, 12_000).load).toBe('sc:1')
    expect(planPlayback(room(), { ref: null, positionMs: 0, durationMs: 0, playing: false }, 12_000).load).toBe('sc:1')
  })

  it('играет, расхождение мелкое — не трогаем и держим звук', () => {
    const p = planPlayback(room(), { ref: 'sc:1', positionMs: 2100, durationMs: 0, playing: true }, 12_000)
    expect(p).toMatchObject({ load: null, play: true, seekMs: null, rate: 1, startInMs: null })
  })

  it('отстали на 1 с — скорость +3 %, убежали — −3 %', () => {
    expect(planPlayback(room(), { ref: 'sc:1', positionMs: 1000, durationMs: 0, playing: true }, 12_000).rate).toBeCloseTo(1.03)
    expect(planPlayback(room(), { ref: 'sc:1', positionMs: 3000, durationMs: 0, playing: true }, 12_000).rate).toBeCloseTo(0.97)
  })

  it('отстали сильно — перемотка на позицию лидера и звук', () => {
    const p = planPlayback(room(), { ref: 'sc:1', positionMs: 100, durationMs: 0, playing: true }, 15_000)
    expect(p).toMatchObject({ seekMs: 5000, play: true, rate: 1 })
  })

  it('пауза у лидера — паузим, встаём на его позицию', () => {
    const paused = room({ playing: false, anchor: { server_ts_ms: 10_000, position_ms: 30_000 } })
    expect(planPlayback(paused, { ref: 'sc:1', positionMs: 5000, durationMs: 0, playing: true }, 40_000)).toMatchObject({ play: false, seekMs: 30_000 })
    expect(planPlayback(paused, { ref: 'sc:1', positionMs: 30_100, durationMs: 0, playing: false }, 40_000)).toMatchObject({ play: false, seekMs: null })
  })

  it('новый трек: якорь в будущем — ждём старта, не играем, у нуля', () => {
    const next = room({ anchor: { server_ts_ms: 20_000 + START_DELAY_MS, position_ms: 0 } })
    expect(planPlayback(next, { ref: 'sc:1', positionMs: 0, durationMs: 0, playing: false }, 20_000)).toMatchObject({ play: false, startInMs: START_DELAY_MS, seekMs: null })
    expect(planPlayback(next, { ref: 'sc:1', positionMs: 4000, durationMs: 0, playing: true }, 20_000)).toMatchObject({ play: false, seekMs: 0, startInMs: START_DELAY_MS })
  })

  it('трек доиграл по часам лидера — стоим на конце: не перезагружаем, не перематываем, звук не нужен', () => {
    // якорь 10 с, трек 60 с: на 71-й секунде часов сервера он давно кончился
    const p = planPlayback(room(), { ref: 'sc:1', positionMs: 0, durationMs: 60_000, playing: false }, 71_000)
    expect(p).toMatchObject({ load: null, play: false, seekMs: null, startInMs: null })
    // ещё играет у нас на последней секунде — ставим на паузу
    expect(planPlayback(room(), { ref: 'sc:1', positionMs: 59_900, durationMs: 60_000, playing: true }, 71_000).play).toBe(false)
    // до конца ещё есть — обычная подстройка, длительность не мешает
    expect(planPlayback(room(), { ref: 'sc:1', positionMs: 2100, durationMs: 60_000, playing: true }, 12_000).play).toBe(true)
  })

  it('лидер вернулся назад по треку после конца — снова играем и перематываем', () => {
    const back = room({ anchor: { server_ts_ms: 70_000, position_ms: 5000 } })
    expect(planPlayback(back, { ref: 'sc:1', positionMs: 0, durationMs: 60_000, playing: false }, 71_000)).toMatchObject({ play: true, seekMs: 6000 })
  })

  it('«Синхронизировать»: расхождение мелкое — всё равно перемотка на якорь, скорость 1×', () => {
    // якорь 10 с, часы 12 с → цель 2000; мы на 2100
    const local = { ref: 'sc:1', positionMs: 2100, durationMs: 0, playing: true }
    expect(planPlayback(room(), local, 12_000).seekMs).toBeNull()
    expect(planPlayback(room(), local, 12_000, true)).toMatchObject({ seekMs: 2000, play: true, rate: 1, startInMs: null })
  })

  it('«Синхронизировать»: подстройка скоростью заменяется перемоткой', () => {
    const p = planPlayback(room(), { ref: 'sc:1', positionMs: 1000, durationMs: 0, playing: true }, 12_000, true)
    expect(p).toMatchObject({ seekMs: 2000, rate: 1, play: true })
  })

  it('«Синхронизировать» на паузе комнаты: встаём на позицию и остаёмся на паузе', () => {
    const paused = room({ playing: false, anchor: { server_ts_ms: 10_000, position_ms: 30_000 } })
    expect(planPlayback(paused, { ref: 'sc:1', positionMs: 30_000, durationMs: 0, playing: false }, 40_000, true)).toMatchObject({ seekMs: 30_000, play: false })
  })

  it('«Синхронизировать»: загрузка трека, будущий якорь и конец трека — как были', () => {
    expect(planPlayback(room(), { ref: 'sc:9', positionMs: 0, durationMs: 0, playing: false }, 12_000, true)).toMatchObject({ load: 'sc:1', seekMs: null })
    const next = room({ anchor: { server_ts_ms: 20_000 + START_DELAY_MS, position_ms: 0 } })
    expect(planPlayback(next, { ref: 'sc:1', positionMs: 0, durationMs: 0, playing: false }, 20_000, true)).toMatchObject({ play: false, startInMs: START_DELAY_MS, seekMs: null })
    expect(planPlayback(room(), { ref: 'sc:1', positionMs: 59_900, durationMs: 60_000, playing: true }, 71_000, true)).toMatchObject({ play: false, seekMs: null })
  })

  it('закрытая или пустая комната — трека нет, звук не нужен', () => {
    expect(currentRef(room({ closed: true }))).toBeNull()
    expect(currentRef(room({ queue: [] }))).toBeNull()
    expect(planPlayback(room({ closed: true }), { ref: 'sc:1', positionMs: 0, durationMs: 0, playing: true }, 0)).toMatchObject({ load: null, play: false })
  })
})

describe('кнопка «Синхронизировать» — кому видна', () => {
  const withMembers = (over: Partial<Room> = {}) =>
    room({
      leader: 'ann',
      host: 'ann',
      members: ['ann', 'bob', 'cat'].map((username) => ({ username, display_name: username, avatar_url: null })),
      ...over,
    })

  it('слушатель с текущим треком — да', () => {
    expect(canResync(withMembers(), 'bob')).toBe(true)
    expect(canResync(withMembers({ leader: 'bob' }), 'cat')).toBe(true)
  })

  it('ведущий и не участник — нет', () => {
    expect(canResync(withMembers(), 'ann')).toBe(false)
    expect(canResync(withMembers({ leader: 'bob' }), 'bob')).toBe(false)
    expect(canResync(withMembers(), 'zed')).toBe(false)
  })

  it('ведущий может вернуться из личной очереди, посторонний — нет', () => {
    const r = withMembers({})
    expect(canResync(r, r.leader, true)).toBe(true)
    expect(canResync(r, 'absent', true)).toBe(false)
  })

  it('нет текущего трека или комната закрыта — нет', () => {
    expect(canResync(withMembers({ queue: [], pos: 0 }), 'bob')).toBe(false)
    expect(canResync(withMembers({ closed: true }), 'bob')).toBe(false)
  })
})

describe('контекст комнаты', () => {
  it('room:<id> узнаётся, чужие контексты — нет', () => {
    expect(isRoomContext(roomContext('r1'))).toBe(true)
    expect(isRoomContext('favorites')).toBe(false)
    expect(isRoomContext(null)).toBe(false)
  })
})

describe('повтор в комнате', () => {
  it('в контексте комнаты повтор выключен, вне комнаты — как выбрал человек', () => {
    expect(repeatIn(roomContext('r1'), 'all')).toBe('off')
    expect(repeatIn(roomContext('r1'), 'one')).toBe('off')
    expect(repeatIn('favorites', 'one')).toBe('one')
    expect(repeatIn(null, 'all')).toBe('all')
  })
})

const flush = () => new Promise((r) => setTimeout(r, 0))

describe('плеер под комнату: не трогаем чужое', () => {
  const resolve = vi.fn(async (ref: string) => ({ ref, title: ref, artist: 'a', duration_ms: 60_000 }) as never)
  let follower: RoomPlayback

  beforeEach(() => {
    Object.assign(h.player, { context: null, contextTitle: null, current: null, positionMs: 0, durationMs: 0, playing: false })
    for (const f of [h.player.pause, h.player.play, h.player.seek, h.player.playList, h.player.setRoomRate, resolve]) f.mockClear()
    follower?.stop()
    follower = new RoomPlayback({ resolve, serverNow: () => 12_000 })
    h.player.setRoomRate.mockClear()
  })

  it('R6 недоступная A отклоняет предложение даже после неудачной прошлой загрузки', async () => {
    const answer = vi.fn()
    follower = new RoomPlayback({resolve:async () => null,serverNow:()=>12000,blendReady:answer})
    follower.follow(room())
    await flush()
    const next = room({rev:2,blend:{id:'b2',stage:'preparing'} as Room['blend']})
    follower.follow(next)
    await flush()
    expect(answer).toHaveBeenCalledWith(next, false)
    follower.stop()
  })

  it('комната пустая, у человека играет своя музыка — ни паузы, ни скорости, ни загрузки', async () => {
    Object.assign(h.player, { context: 'favorites', current: { ref: 'sc:7' }, playing: true })
    follower.follow(room({ queue: [], pos: 0 }))
    await flush()
    expect(h.player.pause).not.toHaveBeenCalled()
    expect(h.player.setRoomRate).not.toHaveBeenCalled()
    expect(h.player.seek).not.toHaveBeenCalled()
    expect(h.player.playList).not.toHaveBeenCalled()
  })

  it('в комнате есть трек — плеер берёт его под комнату', async () => {
    h.player.playList.mockImplementation(async (list: { ref: string }[], _i: number, ctx: string) => {
      Object.assign(h.player, { context: ctx, current: list[0] })
    })
    h.player.positionMs = 2000 // как у лидера по якорю: подстройка не нужна
    follower.follow(room())
    await flush()
    expect(h.player.playList).toHaveBeenCalledWith([expect.objectContaining({ ref: 'sc:1' })], 0, 'room:r1', null, 2000)
    expect(h.player.setRoomRate).toHaveBeenCalledWith(1, 1)
  })

  it('stop: плеер на паузу, скорость пользователя возвращается, контекст комнаты снят', async () => {
    Object.assign(h.player, { context: 'room:r1', contextTitle: 'x', current: { ref: 'sc:1' }, playing: true })
    follower.stop()
    expect(h.player.pause).toHaveBeenCalled()
    expect(h.player.setRoomRate).toHaveBeenLastCalledWith(null)
    expect(h.player.context).toBeNull()
    expect(h.player.contextTitle).toBeNull()
  })

  it('resyncNow: перематывает на якорь сразу и один раз, дальше шаги обычные', async () => {
    Object.assign(h.player, { context: 'room:r1', current: { ref: 'sc:1' }, positionMs: 2100, durationMs: 60_000, playing: true })
    follower.follow(room()) // цель 2000, расхождение мелкое
    await flush()
    expect(h.player.seek).not.toHaveBeenCalled()
    follower.resyncNow()
    await flush()
    expect(h.player.seek).toHaveBeenCalledTimes(1)
    expect(h.player.seek).toHaveBeenCalledWith(2000, false)
    expect(h.player.setRoomRate).toHaveBeenLastCalledWith(1, 1)
    follower.follow(room({ rev: 2 })) // следующий шаг — обычный: перемотки по кругу нет
    await flush()
    expect(h.player.seek).toHaveBeenCalledTimes(1)
  })

  it('resyncNow: трек ещё грузится — просьба ждёт и выполняется, когда трек в плеере', async () => {
    h.player.playList.mockImplementation(async (list: { ref: string }[], _i: number, ctx: string) => {
      Object.assign(h.player, { context: ctx, current: list[0], positionMs: 2100, playing: true })
    })
    follower.follow(room()) // в плеере пусто — грузим sc:1
    follower.resyncNow() // попали во время загрузки: просьба не теряется
    await flush()
    expect(h.player.playList).toHaveBeenCalled()
    expect(h.player.seek).toHaveBeenCalledWith(2000, false)
  })

  it('resyncNow: трек комнаты не нашли — просьба не копится и не срабатывает позже', async () => {
    resolve.mockResolvedValueOnce(null as never).mockResolvedValueOnce(null as never)
    follower.follow(room()) // в плеере пусто, sc:1 не нашли — он «пропавший»
    await flush()
    follower.resyncNow() // один явный повтор, второй отказ тоже снимает флаг
    await flush()
    expect(resolve).toHaveBeenCalledTimes(2)
    Object.assign(h.player, { context: 'room:r1', current: { ref: 'sc:1' }, positionMs: 2100, durationMs: 60_000, playing: true })
    follower.follow(room({ rev: 2 })) // трек появился в плеере сам: перемотки по старой просьбе нет
    await flush()
    expect(h.player.seek).not.toHaveBeenCalled()
  })

  it('поздний ответ из прежней комнаты не меняет плеер новой комнаты даже при том же ref', async () => {
    let release!: () => void
    const delayed = new Promise<void>(done => { release = done })
    resolve.mockImplementationOnce(async ref => {
      await delayed
      return { ref, title: 'old' } as never
    })
    h.player.playList.mockImplementationOnce(async (list: { ref: string }[], _i: number, ctx: string) => {
      Object.assign(h.player, { context: ctx, current: list[0], positionMs: 2000, playing: true })
    })
    follower.follow(room({ rev: 8 }))
    follower.follow(room({ id: 'r2', rev: 1 }))
    await flush()
    expect(resolve).toHaveBeenCalledTimes(2)
    expect(h.player.context).toBe('room:r2')
    h.player.setRoomRate.mockClear()
    release()
    await flush()
    expect(h.player.playList).toHaveBeenCalledTimes(1)
    expect(h.player.setRoomRate).not.toHaveBeenCalled()
    expect(h.player.seek).not.toHaveBeenCalled()
    expect(h.player.pause).not.toHaveBeenCalled()
    expect(h.player.context).toBe('room:r2')
  })

  it('временный отказ источника и явный повтор не снимают общую паузу', async () => {
    resolve.mockRejectedValueOnce(new Error('fixture unavailable'))
    follower.follow(room())
    await flush()
    follower.follow(room({ playing: false, rev: 2 }))
    await flush()
    expect(resolve).toHaveBeenCalledTimes(1)
    expect(h.player.playList).not.toHaveBeenCalled()
    h.player.playList.mockImplementationOnce(async (list: { ref: string }[], _i: number, ctx: string) => {
      Object.assign(h.player, { context: ctx, current: list[0], positionMs: 0, playing: false })
    })
    follower.resyncNow()
    await flush()
    expect(resolve).toHaveBeenCalledTimes(2)
    expect(h.player.playList).toHaveBeenCalledTimes(1)
    expect(h.player.play).not.toHaveBeenCalled()
    follower.follow(room({ playing: true, rev: 3 }))
    await flush()
    expect(h.player.play).toHaveBeenCalledTimes(1)
  })

  it('resyncNow до follow и после stop — ничего не трогает', async () => {
    Object.assign(h.player, { context: 'room:r1', current: { ref: 'sc:1' }, positionMs: 2100, playing: true })
    follower.resyncNow()
    follower.follow(room())
    follower.stop()
    h.player.seek.mockClear()
    follower.resyncNow()
    await flush()
    expect(h.player.seek).not.toHaveBeenCalled()
  })

  it('stop при чужой музыке: не паузим и контекст не трогаем', () => {
    Object.assign(h.player, { context: 'favorites', playing: true })
    follower.stop()
    expect(h.player.pause).not.toHaveBeenCalled()
    expect(h.player.context).toBe('favorites')
  })
})

it('поправка дрейфа умножает общую скорость, перепривязка возвращает её без поправки', () => {
  const local = { ref:'sc:1', positionMs:1500, durationMs:32000, playing:true }
  const fast = room({speed:1.25})
  expect(planPlayback(fast, local, 12000).rate).toBeCloseTo(1.25 * 1.03)
  expect(planPlayback(fast, {...local, positionMs:3500}, 12000).rate).toBeCloseTo(1.25 * 0.97)
  expect(planPlayback(fast, local, 12000, true)).toMatchObject({rate:1.25, seekMs:2500})
  expect(planPlayback(fast, local, 14000)).toMatchObject({rate:1.25, seekMs:5000})
  expect(planPlayback(fast, {...local, positionMs:2500}, 12000).rate).toBe(1.25)
  expect(planPlayback({...fast, playing:false}, local, 12000).rate).toBe(1.25)
})

it('на пределе скорости переходит к эфиру, если поправка не сокращает дрейф', () => {
  const local = { ref: 'sc:1', positionMs: 19000, durationMs: 32000, playing: true }
  expect(planPlayback(room({ speed: 2 }), local, 20000)).toMatchObject({ rate: 2, seekMs: 20000 })
  expect(planPlayback(room({ speed: 0.5 }), { ...local, positionMs: 6000 }, 20000))
    .toMatchObject({ rate: 0.5, seekMs: 5000 })
  expect(planPlayback(room({ speed: 2 }), { ...local, positionMs: 21000 }, 20000))
    .toMatchObject({ rate: 1.94, seekMs: null })
  expect(planPlayback(room({ speed: 0.5 }), { ...local, positionMs: 4000 }, 20000))
    .toMatchObject({ rate: 0.515, seekMs: null })
})
