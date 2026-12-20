import { describe, expect, it } from 'vitest'
import { START_TIMEOUT_MS, VideoTransport } from './transport'
import { YT_BUFFERING, YT_ENDED, YT_PAUSED, YT_PLAYING } from './yt-embed'

const K = 'sc:101|clipAAAAAA1'
const K2 = 'sc:102|clipBBBBBB1'

function setup() {
  const sent: [string, unknown[] | undefined][] = []
  const timers: { fn: () => void; ms: number; off: boolean }[] = []
  const pauses: [string, boolean][] = []
  const blocked: string[] = []
  let ts = 0
  const tv = new VideoTransport({
    send: (func, args) => { sent.push([func, args]) },
    now: () => ts,
    later: (fn, ms) => { const t = { fn, ms, off: false }; timers.push(t); return () => { t.off = true } },
    paused: (key, p) => { pauses.push([key, p]) },
    blocked: key => { blocked.push(key) },
  })
  const fire = () => { for (const t of timers.splice(0)) if (!t.off) t.fn() }
  const funcs = () => sent.map(s => s[0])
  /** Источник — видео, плеер готов и играет. */
  const playing = (key = K, start = 0) => {
    tv.bind(key, start)
    tv.setActive(true)
    tv.onReady(key)
    tv.onState(key, YT_PLAYING)
  }
  return { tv, sent, timers, pauses, blocked, fire, funcs, playing, tick: (ms: number) => { ts += ms } }
}

describe('видео — источник: команды Sonar уходят в YouTube', () => {
  it('готовый плеер-источник запускается один раз; не источник — стоит', () => {
    const s = setup()
    s.tv.bind(K)
    s.tv.onReady(K)
    expect(s.funcs()).toEqual([])
    s.tv.setActive(true)
    s.tv.setActive(true)
    expect(s.funcs()).toEqual(['playVideo'])
  })

  it('«пауза» Sonar — pauseVideo, видео остаётся источником, без ложного «не запустилось»', () => {
    const s = setup()
    s.playing()
    s.tv.toggle()
    expect(s.funcs().at(-1)).toBe('pauseVideo')
    expect(s.tv.want).toBe(false)
    expect(s.tv.active).toBe(true)
    expect(s.pauses).toEqual([[K, true]])
    s.tv.onState(K, YT_PAUSED)
    // своя пауза не считается паузой из YouTube — второго сигнала нет
    expect(s.pauses).toEqual([[K, true]])
    s.fire()
    expect(s.blocked).toEqual([])
    s.tv.toggle()
    expect(s.funcs().at(-1)).toBe('playVideo')
    expect(s.pauses.at(-1)).toEqual([K, false])
  })

  it('пауза кнопкой внутри YouTube отражается в панели; запуск там же — снова «играет»', () => {
    const s = setup()
    s.playing()
    s.tv.onState(K, YT_PAUSED)
    expect(s.tv.want).toBe(false)
    expect(s.pauses).toEqual([[K, true]])
    s.tv.onState(K, YT_PLAYING)
    expect(s.tv.want).toBe(true)
    expect(s.pauses.at(-1)).toEqual([K, false])
  })

  it('пауза кнопкой Sonar → play в YouTube → pause в YouTube: снова ручная пауза, музыка не стартует', () => {
    const s = setup()
    s.playing()
    s.tv.toggle()
    s.tv.onState(K, YT_PAUSED)
    expect(s.tv.want).toBe(false)
    s.tv.onState(K, YT_PLAYING)
    expect(s.tv.want).toBe(true)
    expect(s.pauses.at(-1)).toEqual([K, false])
    s.tv.onState(K, YT_PAUSED)
    expect(s.tv.want).toBe(false)
    expect(s.pauses.at(-1)).toEqual([K, true])
  })

  it('меню закрыло кадр: видео на паузе, но желание пользователя не меняется; открыли — играет дальше', () => {
    const s = setup()
    s.playing()
    s.tv.setCovered(true)
    expect(s.funcs().at(-1)).toBe('pauseVideo')
    s.tv.onState(K, YT_PAUSED)
    expect(s.tv.want).toBe(true)
    expect(s.pauses).toEqual([])
    s.tv.setCovered(false)
    expect(s.funcs().at(-1)).toBe('playVideo')
  })

  it('видео уступило Sonar (не источник) — пауза не считается ручной', () => {
    const s = setup()
    s.playing()
    s.tv.setActive(false)
    expect(s.funcs().at(-1)).toBe('pauseVideo')
    s.tv.onState(K, YT_PAUSED)
    expect(s.tv.want).toBe(true)
    expect(s.pauses).toEqual([])
  })

  it('playVideo без запуска за отведённое время — «окно не дало запустить»; пошло вовремя — тишина', () => {
    const s = setup()
    s.tv.bind(K)
    s.tv.setActive(true)
    s.tv.onReady(K)
    expect(s.timers[0].ms).toBe(START_TIMEOUT_MS)
    s.fire()
    expect(s.blocked).toEqual([K])

    const t = setup()
    t.tv.bind(K)
    t.tv.setActive(true)
    t.tv.onReady(K)
    t.tv.onState(K, YT_BUFFERING)
    t.fire()
    expect(t.blocked).toEqual([K]) // buffering without playback must not cancel the timeout
    const u = setup()
    u.playing()
    u.fire()
    expect(u.blocked).toEqual([])
  })

  it('перемотка Sonar — seekTo в пределах длительности, часы сразу на новом месте', () => {
    const s = setup()
    s.playing()
    s.tv.onDuration(K, 200)
    s.tv.seek(61.5)
    expect(s.sent.at(-1)).toEqual(['seekTo', [61.5, true]])
    expect(s.tv.positionSec()).toBeCloseTo(61.5)
    s.tick(1000)
    expect(s.tv.positionSec()).toBeCloseTo(62.5)
    s.tv.seek(999)
    expect(s.sent.at(-1)).toEqual(['seekTo', [200, true]])
    s.tv.seek(-5)
    expect(s.sent.at(-1)).toEqual(['seekTo', [0, true]])
  })

  it('после перемотки вперёд старая сводка не отбрасывает часы назад', () => {
    const s = setup()
    s.playing(K, 20)
    s.tv.onDuration(K, 150)
    s.tv.seek(80)
    s.tick(200)
    const stale = s.tv.onTime(K, 20.1)
    expect(s.tv.positionSec()).toBeCloseTo(80.2)
    expect(stale).toBe(false)
    const confirmed = s.tv.onTime(K, 80.1)
    expect(s.tv.positionSec()).toBeCloseTo(80.1)
    expect(confirmed).toBe(true)
  })

  it('старая сводка после перемотки назад или быстрой второй перемотки не блокирует часы', () => {
    const s = setup()
    s.playing(K, 80)
    s.tv.seek(40)
    s.tv.seek(10)
    s.tick(200)
    s.tv.onTime(K, 80.1)
    s.tv.onTime(K, 40.1)
    expect(s.tv.positionSec()).toBeCloseTo(10.2)
    s.tv.onTime(K, 10.1)
    expect(s.tv.positionSec()).toBeCloseTo(10.1)
  })

  it('перемотка при паузе не запускает клип и не держит неподтверждённое время бесконечно', () => {
    const s = setup()
    s.playing(K, 50)
    s.tv.toggle()
    s.tv.onState(K, YT_PAUSED)
    s.tv.seek(20)
    s.tv.onTime(K, 50)
    expect(s.tv.positionSec()).toBe(20)
    expect(s.tv.playing).toBe(false)
    s.tick(3_000)
    s.tv.onTime(K, 50)
    expect(s.tv.positionSec()).toBe(50)
    s.tick(500)
    expect(s.tv.positionSec()).toBe(50)
  })

  it('сброс источника с тем же ключом исключает ожидание подтверждения старой перемотки', () => {
    const s = setup()
    s.playing(K, 50)
    s.tv.seek(20)
    s.tv.bind(K, 70)
    s.tv.onTime(K, 55)
    expect(s.tv.positionSec()).toBe(55)
  })

  it('доля буфера только от текущего кадра, без выдуманного процента при загрузке или смене трека', () => {
    const s = setup()
    s.tv.bind(K)
    s.tv.onReady(K)
    s.tv.onState(K, YT_BUFFERING)
    expect(s.tv.buffering).toBe(true)
    expect(s.tv.bufferedFraction).toBeNull()
    for (const bad of [-1, 1.1, NaN]) s.tv.onBuffered(K, bad)
    expect(s.tv.bufferedFraction).toBeNull()
    s.tv.onBuffered(K, .41)
    expect(s.tv.bufferedFraction).toBe(.41)
    s.tv.onState(K, YT_PLAYING)
    expect(s.tv.buffering).toBe(false)
    s.tv.bind(K2)
    s.tv.onBuffered(K, 1)
    expect(s.tv.bufferedFraction).toBeNull()
    expect(s.funcs()).toEqual([])
  })

  it('время плеера: плавно вперёд, назад — только при явной перемотке в YouTube', () => {
    const s = setup()
    s.playing(K, 30)
    expect(s.tv.positionSec()).toBe(30)
    s.tick(500)
    s.tv.onTime(K, 30.4)
    expect(s.tv.positionSec()).toBeGreaterThanOrEqual(30.4)
    s.tv.onTime(K, 30.3) // дрожание сводки — не откатываемся
    expect(s.tv.positionSec()).toBeGreaterThanOrEqual(30.4)
    s.tv.onTime(K, 5) // перемотали назад в самом YouTube
    expect(s.tv.positionSec()).toBeCloseTo(5)
    s.tv.onState(K, YT_ENDED)
    const at = s.tv.positionSec()
    s.tick(3000)
    expect(s.tv.positionSec()).toBeCloseTo(at)
  })

  it('громкость Sonar → YouTube той же кривой, только у готового плеера', () => {
    const s = setup()
    s.tv.bind(K)
    s.tv.setVolume(0.6)
    expect(s.sent).toEqual([])
    s.tv.onReady(K)
    s.tv.setVolume(0.6)
    s.tv.setVolume(2)
    expect(s.sent.filter(x => x[0] === 'setVolume')).toEqual([['setVolume', [36]], ['setVolume', [100]]])
  })

  it('события прошлого плеера после смены записи отбрасываются', () => {
    const s = setup()
    s.playing(K)
    s.tv.onDuration(K, 200)
    s.tv.bind(K2, 0)
    s.tv.setActive(true)
    s.tv.onState(K, YT_PAUSED)
    s.tv.onTime(K, 150)
    s.tv.onDuration(K, 300)
    s.tv.onReady(K)
    expect(s.pauses).toEqual([])
    expect(s.tv.positionSec()).toBe(0)
    expect(s.tv.durationSec).toBe(0)
    expect(s.tv.ready).toBe(false)
    expect(s.tv.want).toBe(true)
    // таймер запуска старого плеера тоже не стреляет в новый
    s.fire()
    expect(s.blocked).toEqual([])
  })
})
