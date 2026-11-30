// Сет-билдер (docs/PACK_2.md §1): порядок выбранных треков для DJ-сета по темпу, тональности и энергии.
// Жадный поиск с просмотром на 2 шага: стоимость перехода = расстояние Camelot + разница темпа в % (с учётом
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

function isJump(a: Item, b: Item): boolean {
  const d = camelotDistance(a.key, b.key)
  return (d !== null && d >= JUMP_KEY) || bpmDiffPct(a.bpm, b.bpm) > JUMP_BPM_PCT
}

/** Порядок сета. Вход — в порядке списка на экране; одинаковые ref — один раз. */
export function buildSet(input: readonly SetInput[], curve: SetCurve): SetResult {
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
    items.push({ ref: x.ref, index: items.length, bpm: x.bpm, key: x.key, energy: trackEnergy({ bpm: x.bpm, loudness: x.loudness }) })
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
  const target = (i: number) => curveTarget(curve, i, n, lo, hi, mean)

  // старт — ближе всех к кривой в начале
  let first = items[0]
  for (const it of items) {
    if (Math.abs(it.energy - target(0)) < Math.abs(first.energy - target(0)) - EPS) first = it
  }
  const order: Item[] = [first]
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

  let jumps = 0
  const rows: SetRow[] = order.map((it, i) => {
    const jump = i > 0 && isJump(order[i - 1], it)
    if (jump) jumps++
    return { ref: it.ref, bpm: it.bpm, key: it.key, analyzed: true, jump }
  })
  return { rows: [...rows, ...without], jumps, analyzed: n }
}
