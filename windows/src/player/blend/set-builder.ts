// Сет-билдер (docs/PACK_2.md §1): порядок выбранных треков для DJ-сета по темпу, тональности и энергии.
// Сравнение двух цепочек с локальными перестановками: стоимость перехода = расстояние Camelot + разница темпа в % (с учётом
// ×2 / ×0,5) + отклонение энергии от выбранной кривой. Треки без анализа — в конец, как были.
// Порт на iPhone — `ios/Sonar/Core/Blend/SetBuilder.swift`: алгоритм и веса менять в обоих местах,
// общий пример — `set-builder.fixture.json` (одинаковый порядок на обеих сторонах).

import { camelot } from './camelot'
import { trackEnergy } from './party-core'

export type SetCurve = 'flat' | 'rise' | 'wave' | 'fall'
export const SET_CURVES: readonly SetCurve[] = ['flat', 'rise', 'wave', 'fall']

/** Цена шага по кругу Camelot. */
export const W_KEY = 1
/** Цена 1 % разницы темпа. */
export const W_BPM = 0.25
/** Цена отклонения энергии от кривой на всю шкалу 0…1. */
export const W_ENERGY = 10
/** Тональность одного из треков неизвестна — как два шага по кругу. */
export const UNKNOWN_KEY_COST = 2
/** Сколько лучших по первому шагу кандидатов смотрим на второй шаг. */
export const LOOKAHEAD_WIDTH = 8
/** Скачок: тональности дальше стольких шагов по кругу… */
export const JUMP_KEY = 2
/** …или темп разошёлся больше чем на столько процентов. */
export const JUMP_BPM_PCT = 8
/** Равные стоимости — по порядку во входе (одинаково на ПК и iPhone, несмотря на округления). */
const EPS = 1e-9

export interface SetInput {
  ref: string
  /** При сборке из списка ref — номер вхождения, sourceRef — исходный трек. */
  sourceRef?: string
  /** null — анализа нет (не посчитался или не вышел). */
  bpm: number | null
  /** 0…11 мажор, 12…23 минор, null — не знаем. */
  key: number | null
  /** ~LUFS; null — анализа нет. */
  loudness: number | null
}

export interface SetRow {
  ref: string
  bpm: number | null
  key: number | null
  analyzed: boolean
  /** Переход в этот трек из предыдущего — скачок по тональности или темпу. */
  jump: boolean
}

export interface SetResult {
  rows: SetRow[]
  /** Сколько скачков в сете. */
  jumps: number
  /** Сколько треков с анализом. */
  analyzed: number
}

interface Item {
  ref: string
  sourceRef: string
  index: number
  bpm: number
  key: number | null
  energy: number
}

const mod = (x: number, m: number) => ((x % m) + m) % m

/**
 * Расстояние по кругу Camelot: та же клетка и параллельная (тот же номер, другая буква) — 0, ±1 — 1, дальше —
 * шагов по кругу (+1, если буква другая). null — тональность не знаем.
 */
export function camelotDistance(a: number | null, b: number | null): number | null {
  if (a === null || b === null) return null
  const ca = camelot(a)
  const cb = camelot(b)
  const step = mod(cb.num - ca.num, 12)
  const d = Math.min(step, 12 - step)
  if (d === 0) return 0
  return ca.minor === cb.minor ? d : d + 1
}

/** Разница темпа в %: половинный и двойной — один и тот же темп. */
export function bpmDiffPct(a: number, b: number): number {
  if (!(a > 0) || !(b > 0)) return 0
  let best = Infinity
  for (const f of [1, 2, 0.5]) {
    const x = a * f
    const pct = (Math.abs(b - x) / x) * 100
    if (pct < best) best = pct
  }
  return best
}

/** Целевая энергия трека на месте i из n. lo / hi / mean — по энергиям треков сета. */
export function curveTarget(curve: SetCurve, i: number, n: number, lo: number, hi: number, mean: number): number {
  const t = n > 1 ? i / (n - 1) : 0
  switch (curve) {
    case 'flat':
      return mean
    case 'rise':
      return lo + (hi - lo) * t
    case 'fall':
      return hi - (hi - lo) * t
    case 'wave':
      // треугольник: с низа к пику на середине и обратно (без cos — одинаково до бита на ПК и iPhone)
      return lo + (hi - lo) * (t <= 0.5 ? 2 * t : 2 - 2 * t)
  }
}

const keyCost = (a: Item, b: Item) => camelotDistance(a.key, b.key) ?? UNKNOWN_KEY_COST

/** Стоимость перехода a → b, когда b встаёт на место с целевой энергией `target`. */
function stepCost(a: Item, b: Item, target: number): number {
  return W_KEY * keyCost(a, b) + W_BPM * bpmDiffPct(a.bpm, b.bpm) + W_ENERGY * Math.abs(b.energy - target)
}

type TempoKey = Pick<Item, 'bpm' | 'key'>
export function isJump(a: TempoKey, b: TempoKey): boolean {
  const d = camelotDistance(a.key, b.key)
  return (d !== null && d >= JUMP_KEY) || bpmDiffPct(a.bpm, b.bpm) > JUMP_BPM_PCT
}

export type SetRanking = 'greedy' | 'twoStep' | 'chain'

interface Cost {
  worst: number
  sum: number
  adjacent: number
  jumps: number
}
const cost = (): Cost => ({ worst: 0, sum: 0, adjacent: 0, jumps: 0 })
function add(c: Cost, a: Item, b: Item, target: number) {
  const step = stepCost(a, b, target)
  c.worst = Math.max(c.worst, step)
  c.sum += step
  if (a.sourceRef === b.sourceRef) c.adjacent++
  if (isJump(a, b)) c.jumps++
}

function noWorse(a: Cost, b: Cost) {
  return a.worst <= b.worst + EPS && a.sum <= b.sum + EPS && a.jumps <= b.jumps
}

function preferred(a: Cost, b: Cost) {
  if (Math.abs(a.worst - b.worst) > EPS) return a.worst < b.worst
  if (a.jumps !== b.jumps) return a.jumps < b.jumps
  return a.sum < b.sum - EPS
}

function totalCost(order: readonly Item[], targets: readonly number[]): Cost {
  const value = cost()
  for (let i = 1; i < order.length; i++) add(value, order[i - 1], order[i], targets[i])
  return value
}

/** Два прохода в пределах восьми позиций. Старт и хвост без анализа остаются на своих местах.
 * У двух строк меняются только переходы к соседям. Общую границу считаем один раз. */
function refine(seed: readonly Item[], targets: readonly number[],
  separate?: { base: Cost; limit: number; preserveLast: boolean }): Item[] {
  const order = seed.slice()
  const n = order.length
  // У закрепления справа оставляем и его соседа, чтобы не менять проверенный стык.
  const last = n - (separate?.preserveLast ? 2 : 1)
  let sum = separate?.base.sum ?? 0
  for (let pass = 0; pass < 2; pass++) {
    let changed = false
    for (let i = 1; i < last; i++) {
      for (let j = i + 1; j <= Math.min(last, i + LOOKAHEAD_WIDTH); j++) {
        const before = cost(), after = cost()
        const swapped = (k: number) => order[k === i ? j : k === j ? i : k]
        const edge = (k: number) => {
          add(before, order[k - 1], order[k], targets[k])
          add(after, swapped(k - 1), swapped(k), targets[k])
        }
        edge(i)
        edge(i + 1)
        if (j > i + 1) edge(j)
        if (j + 1 < n) edge(j + 1)
        const accept = separate
          ? after.adjacent < before.adjacent && after.worst <= separate.base.worst + EPS &&
            after.jumps <= before.jumps && sum + (after.sum - before.sum) <= separate.limit + EPS
          : noWorse(after, before) && preferred(after, before)
        if (accept) {
          if (separate) sum += after.sum - before.sum
          const tmp = order[i]
          order[i] = order[j]
          order[j] = tmp
          changed = true
        }
      }
    }
    if (!changed) break
  }
  return order
}

/** Не ухудшаем прежнюю цепочку ни по одному критерию. По возможности соблюдаем и границы жадного порядка. */
function rank(initial: Item[], greedy: Item[], targets: number[]): Item[] {
  const baseline = totalCost(initial, targets)
  const current = refine(initial, targets)
  const left = totalCost(current, targets)
  const candidate = refine(greedy, targets)
  const right = totalCost(candidate, targets)
  if (noWorse(right, baseline) && (preferred(right, left) || !noWorse(left, totalCost(greedy, targets)))) {
    return candidate
  }
  return noWorse(left, baseline) ? current : initial
}

/** Порядок сета. Вход — в порядке списка на экране; одинаковые ref — один раз. */
export function buildSet(input: readonly SetInput[], curve: SetCurve, ranking: SetRanking = 'chain',
  energy?: (index: number) => number, preserveLast = false): SetResult {
  const seen = new Set<string>()
  const items: Item[] = []
  const without: SetRow[] = []
  for (const x of input) {
    if (seen.has(x.ref)) continue
    seen.add(x.ref)
    if (x.bpm === null || x.loudness === null) {
      without.push({ ref: x.ref, bpm: null, key: null, analyzed: false, jump: false })
      continue
    }
    items.push({ ref: x.ref, sourceRef: x.sourceRef ?? x.ref, index: items.length, bpm: x.bpm, key: x.key, energy: trackEnergy({ bpm: x.bpm, loudness: x.loudness }) })
  }
  const n = items.length
  if (n === 0) return { rows: without, jumps: 0, analyzed: 0 }

  let lo = Infinity
  let hi = -Infinity
  let sum = 0
  for (const it of items) {
    lo = Math.min(lo, it.energy)
    hi = Math.max(hi, it.energy)
    sum += it.energy
  }
  const mean = sum / n
  const target = energy ?? ((i: number) => curveTarget(curve, i, n, lo, hi, mean))

  // старт — ближе всех к кривой в начале
  let first = items[0]
  for (const it of items) {
    if (Math.abs(it.energy - target(0)) < Math.abs(first.energy - target(0)) - EPS) first = it
  }
  let order: Item[] = [first]
  if (ranking !== 'greedy') {
    let rest = items.filter((it) => it !== first)

    for (let j = 1; j < n; j++) {
      const cur = order[order.length - 1]
      const scored = rest
        .map((c) => ({ c, s: stepCost(cur, c, target(j)) }))
        .sort((x, y) => x.s - y.s || x.c.index - y.c.index)
        .slice(0, LOOKAHEAD_WIDTH)
      let best = scored[0].c
      let bestTotal = Infinity
      for (const { c, s } of scored) {
        let ahead = 0
        if (rest.length > 1) {
          ahead = Infinity
          for (const d of rest) if (d !== c) ahead = Math.min(ahead, stepCost(c, d, target(j + 1)))
        }
        const total = s + ahead
        if (total < bestTotal - EPS) {
          best = c
          bestTotal = total
        }
      }
      order.push(best)
      rest = rest.filter((it) => it !== best)
    }
  }
  if (ranking !== 'twoStep') {
    const greedy = [first]
    const pool = items.filter((it) => it !== first)
    for (let j = 1; j < n; j++) {
      const cur = greedy[j - 1]
      let best = 0
      let price = Infinity
      for (let i = 0; i < pool.length; i++) {
        const candidate = stepCost(cur, pool[i], target(j))
        if (candidate < price) {
          price = candidate
          best = i
        }
      }
      greedy.push(pool.splice(best, 1)[0])
    }
    if (ranking === 'greedy') order = greedy
    else {
      const targets = items.map((_, i) => target(i))
      const initial = order
      order = rank(initial, greedy, targets)
      if (order.some((item, i) => i && item.sourceRef === order[i - 1].sourceRef)) {
        // Не ухудшаем самый тяжёлый стык и число скачков. На разделение повторов
        // можно потратить лишь экономию относительно лучшей из двух исходных сумм.
        const base = totalCost(order, targets)
        const limit = Math.max(base.sum, Math.min(totalCost(initial, targets).sum, totalCost(greedy, targets).sum))
        order = refine(order, targets, { base, limit, preserveLast })
      }
    }
  }

  let jumps = 0
  const rows: SetRow[] = order.map((it, i) => {
    const jump = i > 0 && isJump(order[i - 1], it)
    if (jump) jumps++
    return { ref: it.ref, bpm: it.bpm, key: it.key, analyzed: true, jump }
  })
  return { rows: [...rows, ...without], jumps, analyzed: n }
}
