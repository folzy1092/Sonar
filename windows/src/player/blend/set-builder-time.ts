// Время сета на часах. После передачи деки B её вступление уже сыграно, а за хвост эха
// отвечает та же автоматизация. Ни то, ни другое второй раз к длине сета не прибавляем.
import type { BlendAnalysis } from './analysis'
import { MIN_TRACK_MS, expectedB, plannedWallMs, startBar, type BlendSettings } from './controller.svelte'
import { curvesFor } from './curves'
import { preferForPair, type PairBinding } from './pair-feedback'
import { barMs, plan, type BlendKind, type TransitionPlan } from './planner'
import { buildSet, isJump, type SetCurve, type SetResult } from './set-builder'
import { fallbackOverlapMs, protectedPauseEnd, type VocalTiming } from './tail'
import type { EnergyEdit } from './set-builder-energy'
import { energyOrder, rankInOrder } from './set-builder-slots'
import { streamExtent } from '../truncated'

export const SET_LENGTHS = [0, 20, 45, 90] as const
export type SetLength = typeof SET_LENGTHS[number]

export interface TimedTrack {
  ref: string
  sourceRef?: string
  durationMs: number
  analysis: BlendAnalysis | null
  rate: number
  linked: boolean
  vocals?: VocalTiming
  first?: { rate: number; linked: boolean }
}
export type SetPoint<T = number> = { from: T; to: T } & (
  | { kind: 'unknown' }
  | { kind: BlendKind | 'crossfade'; outMs: number; inMs: number; overlapMs: number }
)
export interface TimedSet extends SetResult {
  points: Array<SetPoint<string>>
  durationMs: number
  remainingMs: number
  overlapMs: number
  skippedMs: number
  tempoMs: number
  nextMs: number | null
  dryMs: number
  fallbacks: number
  unknown: number
}
interface Options {
  settings: BlendSettings
  order?: readonly string[]
  /** После замены хвост измеряем только для прогноза, не добавляя соседей. */
  frozen?: boolean
  energy?: EnergyEdit
  /** В рамках одной шторки исходные карты неизменны. Ключ включает режимы, скорости,
   * текст, отметки пары, порядок и доступность до ручной правки. */
  base?: { key: string; cache: Map<SetLength, { key: string; result: TimedSet }> }
  crossfadeMs: number
  feedback?: (a: BlendAnalysis, b: BlendAnalysis) => Promise<PairBinding | undefined>
  current?: () => boolean
}

async function transition(left: TimedTrack, right: TimedTrack, cursor: number, opts: Options) {
  const a = left.analysis, b = right.analysis
  if (!a || !b || a.durationMs < MIN_TRACK_MS) return
  const { settings } = opts
  const input = {
    ...settings, rateA: left.rate, rateB: right.rate, linkedA: left.linked, linkedB: right.linked,
    vocalsA: settings.timing && settings.timing.mode !== 'cutLimit' ? left.vocals : undefined,
    vocalsB: settings.timing?.mode === 'auto' ? right.vocals : undefined,
  }
  // Та же граница готовности B и запасная попытка по срезу, что в BlendController.choose.
  const fits = (p: TransitionPlan) =>
    p.outMs + startBar(p, b) * barMs(a) - cursor >= 1500 * left.rate
  let plans = plan(a, b, input).filter(fits)
  if (!plans.length && input.timing && input.timing.mode !== 'cutLimit') {
    plans = plan(a, b, { ...input, timing: { mode: 'cutLimit' } }).filter(fits)
    if (settings.type === 'auto' && input.timing.mode === 'auto') {
      const pause = protectedPauseEnd(a)
      if (pause !== undefined) plans = plans.filter(p => p.outMs >= pause)
    }
  }
  if (!plans.length) return
  const binding = settings.type === 'auto' && settings.timing?.mode !== 'startBefore'
    ? await opts.feedback?.(a, b) : undefined
  const promote = (p: TransitionPlan) => curvesFor(p, 24_000).promoteBar
  const chosen = binding?.note && binding.current()
    ? preferForPair(plans, binding.note, a, b, p => plannedWallMs(p, p.inAtBar, promote(p), false))
    : plans[0]
  const end = promote(chosen)
  const next = expectedB(chosen, b, end)
  if (!(next >= 0 && next < b.durationMs) || chosen.outMs < cursor) return
  const heard = plannedWallMs(chosen, 0, end, false)
  return {
    next, kind: chosen.kind, outMs: chosen.outMs, inMs: chosen.inMs,
    // Включаем тишину до вступления и после ухода, у «Эха» учитываем полтакта затухания.
    skippedMs: Math.max(0, a.durationMs - chosen.outMs - end * barMs(a)) / left.rate + chosen.inMs / right.rate,
    overlapMs: plannedWallMs(chosen, Math.max(0, chosen.inAtBar), end, false),
    // Заменяем ещё не сыгранный хвост A общей кривой, затем доигрываем остаток B.
    deltaMs: heard - (a.durationMs - chosen.outMs) / left.rate + (b.durationMs - next) / right.rate,
  }
}

/** Целые треки в порядке G04. Слишком длинный можно пропустить, но не обрывать на середине. */
export async function timeSet(
  tracks: readonly TimedTrack[], curve: SetCurve, minutes: SetLength, opts: Options,
): Promise<TimedSet> {
  const target = minutes ? minutes * 60_000 : Number.MAX_SAFE_INTEGER
  const seen = new Set<string>()
  const pool = new Map<string, TimedTrack>()
  for (const track of tracks) {
    if (seen.has(track.ref)) continue
    seen.add(track.ref)
    const a = track.analysis
    const analysis = a && streamExtent(track.durationMs, a.durationMs, false) === 'full' ? a : null
    const durationMs = analysis?.durationMs ?? track.durationMs
    if (!(durationMs > 0 && Number.isFinite(durationMs) && track.rate >= .5 && track.rate <= 2)) continue
    pool.set(track.ref, { ...track, analysis, durationMs })
  }
  const input = [...pool.values()].map(({ ref, sourceRef, analysis: a }) => ({
    ref, sourceRef, bpm: a?.bpm ?? null, key: a?.key ?? null, loudness: a?.loudness ?? null,
  }))
  const order = opts.frozen && opts.order ? [...opts.order, ...pool.keys()] : opts.order
  const ranked = order ? rankInOrder(input, order) : buildSet(input, curve)
  const cached = opts.base?.cache.get(minutes)
  const baseline = cached && cached.key === opts.base?.key
    ? cached.result : await measure(ranked, pool, target, seen.size - pool.size, opts)
  if (opts.base && (!opts.current || opts.current())) opts.base.cache.set(minutes, { key: opts.base.key, result: baseline })
  if (!opts.energy || !baseline.rows.length || (opts.current && !opts.current())) return baseline
  const edited = energyOrder(input, curve, opts.energy, baseline.rows.length)
  if (edited.every((id, i) => ranked.rows[i]?.ref === id)) return baseline
  return measure(rankInOrder(input, edited), pool, target, baseline.unknown, opts)
}

async function measure(
  ranked: SetResult, pool: Map<string, TimedTrack>, target: number, unknown: number, opts: Options,
): Promise<TimedSet> {
  const result: TimedSet = {
    points: [], rows: [], jumps: 0, analyzed: 0, unknown,
    durationMs: 0, remainingMs: target, overlapMs: 0, dryMs: 0, fallbacks: 0,
    skippedMs: 0, tempoMs: 0, nextMs: null,
  }
  let previous: TimedTrack | undefined
  let cursor = 0
  let since = performance.now()
  for (const row of ranked.rows) {
    if (opts.current && performance.now() - since > 12) {
      await new Promise(resolve => setTimeout(resolve, 0))
      since = performance.now()
    }
    if (opts.current && !opts.current()) break
    const base = pool.get(row.ref)!
    const track = !previous && base.first ? { ...base, ...base.first } : base
    const dry = track.durationMs / track.rate
    const blend = previous && await transition(previous, track, cursor, opts)
    // player.maybeCrossfade: отрезки короче 20 с играют до конца, запасная длина в секундах на часах.
    const pause = !blend && previous?.analysis && opts.settings.type === 'auto' && opts.settings.timing?.mode === 'auto'
      ? protectedPauseEnd(previous.analysis) : undefined
    const fallback = !blend && previous && (pause === undefined || previous.durationMs - pause > 12_300 * previous.rate)
      ? Math.min(fallbackOverlapMs(opts.crossfadeMs, previous.durationMs, previous.rate, track.durationMs, track.analysis),
          (previous.durationMs - cursor) / previous.rate) : 0
    const delta = blend?.deltaMs ?? dry - fallback
    if (!(delta > 0)) continue
    const length = result.durationMs + delta
    if (length > target) {
      if (!result.nextMs || length < result.nextMs) result.nextMs = length
      continue
    }
    result.nextMs = null
    if (opts.frozen && opts.order && result.rows.length >= opts.order.length) break
    const jump = !!(previous?.analysis && track.analysis && isJump(previous.analysis, track.analysis))
    result.rows.push({ ...row, jump })
    if (jump) result.jumps++
    if (row.analyzed) result.analyzed++
    if (previous) {
      const from = previous.ref, to = track.ref
      result.points.push(blend
        ? { from, to, kind: blend.kind, outMs: blend.outMs, inMs: blend.inMs, overlapMs: blend.overlapMs }
        : { from, to, kind: 'crossfade', outMs: Math.max(0, previous.durationMs - fallback * previous.rate), inMs: 0, overlapMs: fallback })
    }
    if (previous && !blend) result.fallbacks++
    result.overlapMs += blend?.overlapMs ?? fallback
    result.skippedMs += blend?.skippedMs ?? 0
    result.durationMs += delta
    result.dryMs += dry
    cursor = blend?.next ?? 0
    previous = track
    if (target - result.durationMs < 1) break
  }
  result.tempoMs = result.durationMs - result.dryMs + result.overlapMs + result.skippedMs
  result.remainingMs = target - result.durationMs
  return result
}
