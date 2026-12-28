import { describe, expect, it } from 'vitest'
import { BLEND_DEFAULTS, expectedB, plannedWallMs } from './controller.svelte'
import { curvesFor } from './curves'
import { plan } from './planner'
import type { BlendAnalysis } from './analysis'
import common from './set-builder-time.fixture.json'
import { SET_LENGTHS, timeSet, type TimedTrack } from './set-builder-time'

function row(id: number, durationMs = 180_000, rate = 1, bpm = 0): TimedTrack {
  const ref = 'sc:' + id
  const fill = (n: number) => Array(90).fill(n)
  const analysis: BlendAnalysis | null = bpm ? {
    version: 2, ref, durationMs, startMs: 0, endMs: durationMs, bpm, bpmConf: .9,
    beatMs: 60_000 / bpm, firstBeatMs: 0, downbeat: 0, gridStable: true, key: 0, keyConf: .8, loudness: -10,
    bars: { energy: fill(.5), low: fill(.5), mid: fill(.3), onsets: fill(.5), kicks: fill(0x1111) },
    phrases: [{ bar: 0, kind: 'intro' }, { bar: 16, kind: 'body' }, { bar: 64, kind: 'outro' }],
  } : null
  return { ref, durationMs, analysis, rate, linked: false }
}
const options = { settings: { ...BLEND_DEFAULTS, timing: { mode: 'auto' as const } }, crossfadeMs: 6_000 }

describe('G01 · время звучания сета', () => {
  it.each([20, 45, 90] as const)('на %d мин без анализа учитывает запасной переход и скорость', async minutes => {
    const tracks = Array.from({ length: 100 }, (_, i) => row(i, 180_000, 1.25))
    const result = await timeSet(tracks, 'wave', minutes, options)
    const n = Math.floor((minutes * 60_000 - 6_000) / (144_000 - 6_000))
    expect(result.rows).toHaveLength(n)
    expect(result.durationMs).toBe(144_000 * n - 6_000 * (n - 1))
    expect(result.remainingMs).toBe(minutes * 60_000 - result.durationMs)
    expect(result.fallbacks).toBe(n - 1)
    expect(result.overlapMs).toBe(6_000 * (n - 1))
    expect(result.dryMs).toBe(144_000 * n)
    expect(result.analyzed).toBe(0)
  })
  it('учитывает выход A, фактическую скорость B, его вход и кривую общего темпа без двойного счёта', async () => {
    const a = row(1, 180_000, 1, 120), b = row(2, 180_000, 1.04, 120)
    const p = plan(a.analysis!, b.analysis!, { ...options.settings, rateA: a.rate, rateB: b.rate, linkedA: false, linkedB: false })[0]
    expect(p.sync).toBe(true)
    const end = curvesFor(p, 24_000).promoteBar
    const result = await timeSet([a,b], 'flat', 20, options)
    expect(result.durationMs).toBeCloseTo(
      p.outMs + plannedWallMs(p, 0, end, false) + (b.durationMs - expectedB(p, b.analysis!, end)) / b.rate, 3)
    expect(result.overlapMs).toBeCloseTo(plannedWallMs(p, Math.max(0, p.inAtBar), end, false), 3)
    expect(result.fallbacks).toBe(0)
  })
  it('не дублирует трек, берёт короткий вместо лишнего полного и не приписывает длину неизвестному', async () => {
    const tracks = [row(1, 1_000_000), row(1), row(2, 400_000), row(3, 206_000), row(4, 0), row(5, NaN)]
    const result = await timeSet(tracks, 'wave', 20, options)
    expect(result.rows.map(t => t.ref)).toEqual(['sc:1', 'sc:3'])
    expect(result.remainingMs).toBe(0)
    expect(result.unknown).toBe(2)
    expect(tracks[0].durationMs).toBe(1_000_000)
  })
  it('если всё длиннее цели, показывает минимальный прогноз и не включает ни одного трека', async () => {
    const result = await timeSet([row(1, 1_900_000), row(2, 1_230_000)], 'wave', 20, options)
    expect(result.rows).toEqual([])
    expect(result.nextMs).toBe(1_230_000)
    expect(result.remainingMs).toBe(1_200_000)
  })
  it('нет длины ни у одной записи', async () => {
    const result = await timeSet([row(1, 0), row(2, -1)], 'flat', 20, options)
    expect(result.rows).toEqual([])
    expect(result.unknown).toBe(2)
  })
  it('записи короче 20 с проигрываются до конца без кроссфейда', async () => {
    const result = await timeSet([row(1, 10_000), row(2, 12_000)], 'rise', 45, options)
    expect(result.durationMs).toBe(22_000)
    expect(result.overlapMs).toBe(0)
  })
  it('использует длительность полного анализа и сохраняет доступные цели', async () => {
    const a = row(1, 180_000, 2, 120)
    a.durationMs = 0
    expect((await timeSet([a], 'fall', 20, options)).durationMs).toBe(90_000)
    expect(SET_LENGTHS).toEqual([20, 45, 90])
  })
})

it('G01 · различаем пропущенные края, слышимое наложение и смену скорости', async () => {
  const tracks = Array.from({ length: common.tracks }, (_, i) => row(i, common.trackMs, common.rate, common.bpm))
  for (const t of tracks) t.analysis!.phrases = [
    {bar:0,kind:'intro'}, {bar:16,kind:'body'}, {bar:32,kind:'build'},
    {bar:48,kind:'drop'}, {bar:64,kind:'body'}, {bar:80,kind:'outro'},
  ]
  for (const {minutes,count,...expected} of common.cases) {
    const preview = await timeSet(tracks, 'wave', minutes as 20 | 45 | 90, options)
    expect(preview.rows).toHaveLength(count)
    expect(preview).toMatchObject({...expected, tempoMs:0})
  }
})

it('G01 · короткий отрывок вместо полной карты не сокращает сет до длины превью', async () => {
  const preview = row(1, 30_000, 1, 120)
  preview.durationMs = 180_000
  const result = await timeSet([preview, row(2)], 'wave', 20, options)
  expect(result.analyzed).toBe(0)
  expect(result.durationMs).toBe(354_000)
  expect(result.fallbacks).toBe(1)
})

it('G01 · разовая скорость действует только на первый выбранный трек', async () => {
  const tracks = [row(1), row(2), row(3)].map(track => ({ ...track, first: { rate: 1.25, linked: true } }))
  const result = await timeSet(tracks, 'wave', 20, options)
  expect(result.dryMs).toBe(504_000)
  expect(result.durationMs).toBe(492_000)
  expect(result.overlapMs).toBe(12_000)
})

it('G01 · неизвестная скорость и битая длина не превращаются в нулевую длительность', async () => {
  const result = await timeSet([row(1, 1, NaN), row(2, 60_000, 0), row(3, Infinity), row(4)], 'flat', 20, options)
  expect(result.unknown).toBe(3)
  expect(result.rows.map(t => t.ref)).toEqual(['sc:4'])
  expect(result.durationMs).toBe(180_000)
})

it('G01 · эхо считает только полтакта затухания, не прибавляет хвост второй раз', async () => {
  const a = row(1, 180_000, 1, 120), b = row(2, 180_000, 1, 120)
  const echo = { ...options, settings: { ...options.settings, type: 'echo' as const } }
  const p = plan(a.analysis!, b.analysis!, { ...echo.settings, rateA: 1, rateB: 1, linkedA: false, linkedB: false })[0]
  const result = await timeSet([a, b], 'flat', 20, echo)
  expect(p.kind).toBe('echo')
  expect(result.overlapMs).toBe(1000)
  expect(result.durationMs).toBe(p.endAMs + b.durationMs - p.inMs)
  expect(result.tempoMs).toBeCloseTo(0, 2)
})

it('G05 · замена считает превышение, не добавляя подходящий хвост к зафиксированным местам', async () => {
  const tracks = Array.from({ length: 16 }, (_, i) => row(i, 180_000, 1, 120))
  const initial = await timeSet(tracks, 'wave', 20, options)
  expect(initial.nextMs).toBeGreaterThan(1_200_000)
  const order = initial.rows.map(t => t.ref)
  for (const ms of [180_000, 25_000, 180_000]) {
    tracks[3] = row(3, ms, 1, 120)
    const result = await timeSet(tracks, 'wave', 20, { ...options, order, frozen: true })
    expect(result.rows.map(t => t.ref)).toEqual(order)
    if (ms === 180_000) {
      expect(result.durationMs).toBe(initial.durationMs)
      expect(result.nextMs).toBe(initial.nextMs)
    } else expect(result.nextMs).toBeNull()
  }
})

it('G07 · запасные переходы сохраняют авторскую паузу и длину джингла', async () => {
  const a = row(1, 180000, 1, 120)
  const b = row(2, 30000)
  const predict = (x: TimedTrack, y: TimedTrack) => timeSet([x,y], 'flat', 20, { ...options, order:[x.ref,y.ref] })
  a.analysis!.sections = [{ bar:80, role:'break', confidence:.9 }, { bar:87, role:'outro', confidence:.9 }]
  const kept = await predict(a,b)
  expect(kept.overlapMs).toBe(0)
  expect((await predict(row(1), row(2,400))).overlapMs).toBe(0)
  expect((await predict(row(1), row(2,1200))).overlapMs).toBe(200)
  expect((await predict(row(1), row(2,30000))).overlapMs).toBe(5000)
})
