// Планировщик сведения (docs/BLEND.md §7): по анализу A и B и настройкам — где выйти из A, где войти в B и
// каким видом. Чистая детерминированная функция `plan(a, b, opts)`: перебирает такты конца A, такты входа B
// и виды, оценивает каждую тройку суммой весов (§7.2) и отдаёт топ-8 («Другой момент» берёт следующий).
//
// Время везде — позиция в самом треке (мс). Такт A номер k начинается в
// `firstBeatMs + (downbeat + 4k)·beatMs`; такты можно брать и за концом музыки (там тишина или затухание).
// «Якорь» — такт A, на котором A замолкает: для бас-свапа, фильтра и плавного — конец наложения, для эха —
// «раз» после последней доли фразы (сухой A гаснет, хвост эха идёт дальше), для «На дроп» — вход дропа B.

import { climaxEnd, cutFactor } from './sections'
import { overlapKey } from './local-key'
import { localSync } from './pulse'
import { acousticSpans, bassTransfer, denseAt, reliableSpans, vocalOverlap, voiceContext } from './arrangement'
import { ECHO_DRY_FADE_BARS } from './curves'
export { ECHO_DRY_FADE_BARS } from './curves'
import type { BlendAnalysis } from './analysis'
import { BEATS_PER_BAR, type PhraseKind } from './structure'
import { SILENT_LUFS } from './loudness'
import { type KeyMatch, keyMatch } from './camelot'
import { analyzeBlendTail, fitsBlendMaterial, rhythmicEntries, type VocalTiming } from './tail'

export const BLEND_KINDS = ['bass', 'filter', 'echo', 'smooth', 'drop'] as const
export type BlendKind = (typeof BLEND_KINDS)[number]
export type BlendType = 'auto' | BlendKind

/** Долгое наложение двух треков — тут важна тональность и вокал. */
const OVERLAP_KINDS: ReadonlySet<BlendKind> = new Set(['bass', 'filter', 'smooth'])

export const TOP_PLANS = 8
/** Длина перехода в тактах — целая, чтобы «Коротко · Норм · Длинно» не слипались ни при каком темпе. */
const MIN_BARS = 2
const MAX_BARS = 32
/** С такой длины (тактов) — только чётные: при 3–4 тактах на медленном темпе иначе слипаются длины. */
const EVEN_FROM = 3.5
/** «Плавный» — вдвое длиннее выбранной длины. */
const SMOOTH_FACTOR = 2
/** «Эхо»: сколько тактов эхо набирается до «раз» (при длине от 6 тактов — 2). */
const ECHO_LEAD_LONG_FROM = 6
/** A должен доиграть до конца своей части перехода с запасом: иначе `ended` оборвёт переход. */
const END_SAFE_MS = 300
const MAX_GAIN_DB = 9
/** Тактов по краям наложения для энергии. */
const EDGE_BARS = 2
const CALM = 0.4
const LOUD = 0.6
const SPECTRUM_GAP = 0.35
const VOCAL_FROM = 0.5
/** Сколько теряет вид при несовместимой тональности (§7.4). */
const CLASH_FIT = 0.5
const BEAT_RATIOS = [0.5, 1, 2] as const

/** Веса слагаемых оценки (§7.2). */
export const WEIGHTS = { tempo: 3, key: 2, energy: 2, phrases: 1.5, cut: 1, vocal: 1, fit: 1, rating: 0.5 } as const
export type ScorePart = keyof typeof WEIGHTS
const WEIGHT_SUM = Object.values(WEIGHTS).reduce((s, w) => s + w, 0)

export type BlendTiming = { mode: 'auto' | 'cutLimit' } | { mode: 'startBefore'; seconds: number }
export type BlendTimingReason = 'afterVocal' | 'beforeFade' | 'requestedStart'

export interface PlanOpts {
  /** Old callers keep the same results. Source-specific vocal cues are not part of the audio cache. */
  timing?: BlendTiming
  vocalsA?: VocalTiming
  vocalsB?: VocalTiming
  heldTempo?: boolean
  /** `audio.blend_type`. */
  type: BlendType
  /** `audio.blend_length`, с. */
  lengthSec: number
  /** `audio.blend_cut`: сколько можно срезать с конца A и с начала B, с. */
  cutSec: number
  /** `audio.blend_tempo`: допуск темпа, %. */
  tempoTolPct: number
  /** `audio.blend_key`: можно сдвигать тон B. */
  keyShift: boolean
  /** Собственные скорости треков (§6.3) и связана ли с ней высота тона. */
  rateA: number
  rateB: number
  linkedA: boolean
  linkedB: boolean
  /** Перевес 👍/👎 по видам за 60 дней, −1…1 (§8.6). */
  ratings?: Partial<Record<BlendKind, number>>
}

export interface TransitionPlan {
  kind: BlendKind
  /** Темп сводится и доли совпадают. */
  sync: boolean
  /** Длина перехода в тактах A. */
  bars: number
  /** Позиция A в начале перехода (начало такта). */
  outMs: number
  /** Позиция A, где он замолкает (конец полосы прогресса, §6.5). */
  endAMs: number
  /** Позиция B, с которой он стартует (начало такта). */
  inMs: number
  /** На каком такте перехода стартует B: 0 — сразу, у «Эха» — 1, у «На дроп» — в конце разгона. */
  inAtBar: number
  /** Эффективные темпы с собственными скоростями, уд/мин. */
  tempoA: number
  tempoB: number
  /** B считается в удвоенной (2) или половинной (0.5) сетке. */
  beatRatio: number
  /** Сдвиг тона B на время перехода, полутонов. */
  shift: number
  /** Поправка громкости B под A, дБ. */
  gainDb: number
  /** Срезано с конца A и с начала B, мс. */
  cutOutMs: number
  cutInMs: number
  /** 0…1. */
  score: number
  parts: Record<ScorePart, number>
  timingReason?: BlendTimingReason
  bassSwapBar?: number
  /** Укороченная атака B, чтобы было слышно затакт. */
  vocalPickup?: boolean
  /** Конец достоверной строки A в тактах общего времени. */
  phraseEndBar?: number
  /** В A есть естественная пауза перед сильной долей B. */
  naturalBreak?: boolean
  ambientTrim?: number[]
  highTrimA?: number[]
  highTrimB?: number[]
}

export interface Shape {
  bars: number
  /** Тактов A до якоря. */
  lead: number
  inAtBar: number
}

interface Pair {
  a: BlendAnalysis
  b: BlendAnalysis
  opts: PlanOpts
  voice: ReturnType<typeof voiceContext>
  voiceWeight: number
  lastWordEnd: number
  climaxEndBar: number
  firstWord?: number
  vocalPickup: boolean
  tempoA: number
  tempoB: number
  beatRatio: number
  syncOk: boolean
  tempoScore: number
  base: number
  keySync: KeyMatch
  keyFree: KeyMatch
  keyFixed: KeyMatch
  phrasesA: Map<number, PhraseKind>
  phrasesB: Map<number, PhraseKind>
  gainDb: number
}

interface Candidate {
  length?: number
  kind: BlendKind
  anchor: number
  entry: number
}

const clamp = (x: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, x))
const round = (x: number, digits: number) => Math.round(x * 10 ** digits) / 10 ** digits

export const barMs = (t: BlendAnalysis) => BEATS_PER_BAR * t.beatMs
export const barTime = (t: BlendAnalysis, bar: number) => t.firstBeatMs + (t.downbeat + BEATS_PER_BAR * bar) * t.beatMs

function mean(xs: number[], from: number, to: number): number {
  let sum = 0
  let n = 0
  for (let i = Math.max(0, from); i < to; i++, n++) sum += xs[i] ?? 0
  return n > 0 ? sum / n : 0
}

/** Длина перехода в тактах: секунды при темпе A, до целого такта, от 4 тактов — до чётного (ровнее по фразам), 2…32. */
export function lengthBars(lengthSec: number, tempo: number): number {
  const bars = (lengthSec * tempo) / 60 / BEATS_PER_BAR
  const whole = bars < EVEN_FROM ? Math.round(bars) : 2 * Math.round(bars / 2)
  return clamp(whole, MIN_BARS, MAX_BARS)
}

/** B ближе к удвоенному или половинному темпу A, чем к тому же, — считаем его в такой сетке. */
function beatRatioOf(ratio: number): number {
  return BEAT_RATIOS.reduce((best, k) => (Math.abs(Math.log2(ratio / k)) < Math.abs(Math.log2(ratio / best)) ? k : best))
}

const drift = (linked: boolean, rate: number) => (linked && rate > 0 ? 12 * Math.log2(rate) : 0)

function pairOf(a: BlendAnalysis, b: BlendAnalysis, opts: PlanOpts): Pair {
  const voicesA = reliableSpans(opts.vocalsA, a.durationMs)
  const voicesB = reliableSpans(opts.vocalsB, b.durationMs)
  const tempoA = a.bpm * opts.rateA
  const tempoB = b.bpm * opts.rateB
  const beatRatio = beatRatioOf(tempoB / tempoA)
  const diff = Math.abs(tempoB / beatRatio / tempoA - 1)
  const tol = Math.max(0, opts.tempoTolPct) / 100
  const tempoScore = tol > 0 ? clamp(1 - diff / tol, 0, 1) : diff < 1e-6 ? 1 : 0
  const syncOk = diff <= tol + 1e-9 && a.gridStable && b.gridStable
  const driftA = drift(opts.linkedA, opts.rateA)
  // в синке B играет со скоростью, при которой его доли совпадают с долями A
  const syncRateB = (tempoA * beatRatio) / b.bpm
  const keyOpts = (rateB: number, allowShift: boolean) => ({ driftA, driftB: drift(opts.linkedB, rateB), allowShift })
  const firstWord = voicesB.find(s => s.role === 'main')?.startMs
  // Сохраняем затакт без подстановки вымышленных таймингов слов.
  const pickup = opts.timing?.mode === 'auto' && b.version >= 2 &&
    barTime(b, 0) - b.startMs >= 250 * opts.rateB &&
    [0, 1].every(i => b.bars.mid[i] >= .62 && b.bars.energy[i] >= .25)
  const silent = a.loudness <= SILENT_LUFS || b.loudness <= SILENT_LUFS
  return {
    a,
    b,
    opts,
    voice: voiceContext(voicesA.length ? voicesA : acousticSpans(a), voicesB.length ? voicesB : acousticSpans(b)),
    voiceWeight: (voicesA.length ? 1 : 0.4) * (voicesB.length ? 1 : 0.4),
    climaxEndBar: climaxEnd(a.bars.energy, a.phrases, a.gridStable),
    lastWordEnd: voicesA.reduce((end,s) => s.role === 'main' ? Math.max(end, s.endMs) : end, 0),
    firstWord,
    // Затакт раньше первой сильной доли. Оставляем до слова минимум 250 мс, если они есть, без привязки к ритму.
    vocalPickup: opts.type === 'auto' && (firstWord === undefined ? pickup : firstWord - barTime(b, 0) < 250 * opts.rateB),
    tempoA,
    tempoB,
    beatRatio,
    syncOk,
    tempoScore,
    base: lengthBars(opts.lengthSec, tempoA),
    keySync: keyMatch(a.key, b.key, keyOpts(syncRateB, opts.keyShift)),
    keyFree: keyMatch(a.key, b.key, keyOpts(opts.rateB, opts.keyShift)),
    keyFixed: keyMatch(a.key, b.key, keyOpts(opts.rateB, false)),
    phrasesA: new Map(a.phrases.map((p) => [p.bar, p.kind])),
    phrasesB: new Map(b.phrases.map((p) => [p.bar, p.kind])),
    gainDb: silent ? 0 : round(clamp(a.loudness - b.loudness, -MAX_GAIN_DB, MAX_GAIN_DB), 1),
  }
}

/** Форма вида при длине `base` тактов: все виды растут с настройкой длины. */
export function shapeOf(kind: BlendKind, base: number): Shape {
  if (kind === 'echo') {
    // эхо набирается `lead` тактов до «раз», хвост — половина длины
    const lead = base >= ECHO_LEAD_LONG_FROM ? 2 : 1
    return { bars: lead + Math.max(MIN_BARS, Math.round(base / 2)), lead, inAtBar: lead }
  }
  if (kind === 'drop') {
    const bars = Math.max(MIN_BARS, Math.ceil(base / 2))
    return { bars, lead: bars, inAtBar: bars }
  }
  const bars = kind === 'smooth' ? Math.min(MAX_BARS, base * SMOOTH_FACTOR) : base
  return { bars, lead: bars, inAtBar: 0 }
}

/** Какие виды пробовать. Ручной вид — всегда он (без синка — на своих скоростях, §6.3); «Авто» без синка
 *  не берёт бас-свап и дроп: две разные сетки на одном басу — каша. */
export function kindsFor(type: BlendType, syncOk: boolean): BlendKind[] {
  if (type === 'auto') return syncOk ? [...BLEND_KINDS] : ['filter', 'echo', 'smooth']
  return [type]
}

/** Такты A, где он может замолкнуть: от `endMs − cut` до такта за концом музыки, но не за концом файла. */
function anchorsOf(a: BlendAnalysis, cutMs: number): number[] {
  const from = a.endMs - cutMs
  const to = Math.min(a.durationMs, a.endMs + barMs(a))
  const out: number[] = []
  // Analysis stores only complete bars. At most one extra bar can straddle the end.
  for (let k = 0; k <= a.bars.energy.length + 1 && barTime(a, k) <= to; k++) {
    if (barTime(a, k) >= from) out.push(k)
  }
  return out
}

/** Такты B, с которых он может стартовать: не дальше `startMs + cut` и в пределах музыки. */
function entriesOf(b: BlendAnalysis, cutMs: number): number[] {
  const out: number[] = []
  for (let j = 0; j < b.bars.energy.length && barTime(b, j) <= b.startMs + cutMs; j++) {
    if (barTime(b, j) >= 0) out.push(j)
  }
  return out
}

function startScore(phrases: Map<number, PhraseKind>, bar: number): number {
  if (phrases.get(bar) === 'outro') return 1
  if (phrases.has(bar)) return 0.8
  return bar % 4 === 0 ? 0.4 : 0.1
}

function endScore(phrases: Map<number, PhraseKind>, nBars: number, bar: number): number {
  // замолкнуть к концу музыки или прямо перед аутро (аутро срезаем — для этого и «Можно срезать»)
  if (bar === nBars || phrases.get(bar) === 'outro') return 1
  if (bar > nBars) return 0.6
  if (phrases.has(bar)) return 0.9
  return bar % 4 === 0 ? 0.4 : 0.1
}

function inScore(phrases: Map<number, PhraseKind>, bar: number, kind: BlendKind): number {
  const at = phrases.get(bar)
  if (kind === 'drop' ? at === 'drop' : bar === 0 || at === 'intro') return 1
  if (at) return 0.8
  return bar % 4 === 0 ? 0.4 : 0.1
}

/** Вид фразы, в которой лежит такт. */
function phraseAt(t: BlendAnalysis, bar: number): PhraseKind | null {
  let kind: PhraseKind | null = null
  for (const p of t.phrases) if (p.bar <= bar) kind = p.kind
  return kind
}

interface Facts {
  syncOk: boolean
  clash: boolean
  calm: boolean
  loud: boolean
  outroA: boolean
  introB: boolean
  dropB: boolean
  spectrumGap: boolean
}

/** Насколько вид подходит паре (§7.5): не правило, а бонус. */
function kindFit(kind: BlendKind, f: Facts): number {
  let fit: number
  // эхо — для несовместимых тональностей; просто разный темп мягче проходит фильтром
  if (kind === 'echo') fit = f.clash ? 1 : 0.3
  else if (kind === 'smooth') fit = f.calm ? 1 : 0.4
  else if (kind === 'bass') fit = f.outroA && f.introB ? 1 : 0.5
  else if (kind === 'drop') fit = f.dropB ? (f.loud ? 1 : 0.6) : 0.1
  // без синка фильтр — самый мягкий: сетки расходятся, но басы и верх не дерутся
  else fit = f.syncOk ? (f.spectrumGap ? 1 : 0.5) : 0.7
  return OVERLAP_KINDS.has(kind) && f.clash ? fit * CLASH_FIT : fit
}

function keyFor(p: Pair, kind: BlendKind, sync: boolean, out: number, entry: number, nA: number, nB: number): { term: number; match: KeyMatch } {
  if (!OVERLAP_KINDS.has(kind)) {
    // наложения нет или оно — хвост эха: тон не сдвигаем, а несовместимость почти не слышна
    return { term: Math.max(0.5, p.keyFixed.score), match: { ...p.keyFixed, shift: 0 } }
  }
  const { a, b, opts } = p
  if (a.bars.localKey || b.bars.localKey) {
    const keyA = overlapKey(a.bars, out, nA)
    const keyB = overlapKey(b.bars, entry, nB)
    const rateB = sync ? p.tempoA * p.beatRatio / b.bpm : opts.rateB
    const match = keyMatch(keyA, keyB, {
      driftA: drift(opts.linkedA, opts.rateA), driftB: drift(opts.linkedB, rateB),
      allowShift: opts.keyShift && a.key === keyA && b.key === keyB,
    })
    return { term: match.score, match }
  }
  const match = sync ? p.keySync : p.keyFree
  return { term: match.score, match }
}

function evaluate(p: Pair, c: Candidate): TransitionPlan | null {
  const { a, b, opts } = p
  const shape = c.length === undefined ? shapeOf(c.kind, p.base) : { bars:c.length, lead:c.length, inAtBar:0 }
  const outBar = c.anchor - shape.lead
  const outMs = barTime(a, outBar)
  if (outBar < 0 || outMs < a.startMs) return null
  // где A замолкает на самом деле: у «Эха» сухой A ещё гаснет полтакта после «раз»
  const silentMs = barTime(a, c.anchor) + (c.kind === 'echo' ? ECHO_DRY_FADE_BARS * barMs(a) : 0)
  if (silentMs > a.durationMs - END_SAFE_MS) return null
  if (p.vocalPickup && c.kind !== 'filter') return null
  const syncOk = !p.vocalPickup && p.syncOk && localSync(a.bars, b.bars, outBar, c.entry, shape.bars, p.beatRatio)
  if (!syncOk && opts.type === 'auto' && (c.kind === 'bass' || c.kind === 'drop')) return null
  const sync = c.kind !== 'echo' && syncOk
  const nA = a.bars.energy.length
  const overlapB = Math.max(1, Math.round(shape.bars * p.beatRatio))
  const energyA = mean(a.bars.energy, c.anchor - EDGE_BARS, c.anchor)
  const energyB = mean(b.bars.energy, c.entry, c.entry + EDGE_BARS)
  const midA = mean(a.bars.mid, outBar, c.anchor)
  const midB = mean(b.bars.mid, c.entry, c.entry + overlapB)
  const endAMs = barTime(a, c.anchor)
  const inMs = p.vocalPickup ? Math.max(0, Math.min(b.startMs, (p.firstWord ?? b.startMs) - 250 * opts.rateB)) : barTime(b, c.entry)
  const auto = opts.type === 'auto' && opts.timing?.mode === 'auto'
  if (opts.type === 'auto' && p.firstWord !== undefined && inMs > p.firstWord) return null
  const tight = p.vocalPickup || (auto && !sync && denseAt(a, c.anchor - 2) && denseAt(b, c.entry))
  if (tight && c.kind === 'filter') shape.inAtBar = shape.bars - 1
  const together = shape.bars - shape.inAtBar
  // Время B в файле. При синхронизации обе деки движутся по общим долям.
  // После дропа у B остаётся ещё два такта, пока звучит хвост первой деки.
  const ratio = sync ? p.beatRatio : p.tempoB / p.tempoA
  const usedB = (c.kind === 'drop' ? 2 : together) * ratio * barMs(b)
  if (inMs + usedB > b.durationMs - END_SAFE_MS) return null
  if (!fitsBlendMaterial(a, b, outMs, endAMs, inMs, usedB, auto)) return null
  const keyBarsB = Math.max(1, Math.ceil(together * ratio))
  const key = keyFor(p, c.kind, sync, outBar + shape.inAtBar, c.entry, together, keyBarsB)
  const cutOutMs = Math.max(0, a.endMs - endAMs)
  const cutInMs = Math.max(0, inMs - b.startMs)
  const cutMs = Math.max(0, Number.isFinite(opts.cutSec) ? opts.cutSec : 0) * 1000
  // у бас-свапа B входит тихо, а слышно, где меняются басы: свап на начале фразы B (лучше всего — на дропе)
  // ценится не меньше входа на интро
  const inPhrase =
    c.kind === 'bass'
      ? Math.max(
          inScore(p.phrasesB, c.entry, c.kind),
          inScore(p.phrasesB, c.entry + Math.round((shape.bars / 2) * p.beatRatio), 'drop'),
        )
      : inScore(p.phrasesB, c.entry, c.kind)
  const phraseA =
    shape.inAtBar === 0
      ? (startScore(p.phrasesA, outBar) + endScore(p.phrasesA, nA, c.anchor)) / 2
      : endScore(p.phrasesA, nA, c.anchor)
  const facts: Facts = {
    syncOk,
    clash: (a.bars.localKey || b.bars.localKey) ? key.match.clash : p.keySync.clash,
    calm: energyA < CALM && energyB < CALM,
    loud: energyA > LOUD,
    outroA: phraseAt(a, outBar) === 'outro',
    introB: c.entry === 0 || phraseAt(b, c.entry) === 'intro',
    dropB: p.phrasesB.get(c.entry) === 'drop',
    spectrumGap: Math.abs(mean(a.bars.low, outBar, c.anchor) - mean(b.bars.low, c.entry, c.entry + overlapB)) > SPECTRUM_GAP,
  }
  const parts: Record<ScorePart, number> = {
    tempo: p.syncOk && !syncOk ? 0 : p.tempoScore,
    key: key.term,
    energy: 1 - Math.abs(energyA - energyB),
    phrases: (phraseA + inPhrase) / 2,
    // за пределом «Можно срезать» A бывает только при «Начать за N с»: там срез не штрафуется ниже нуля
    cut: cutMs > 0 ? Math.max(0, 1 - (cutOutMs + cutInMs) / (2 * cutMs)) : 1,
    vocal: OVERLAP_KINDS.has(c.kind) ? 1 - clamp((Math.min(midA, midB) - VOCAL_FROM) * 2, 0, 1) : 1,
    fit: kindFit(c.kind, facts),
    rating: 1 + Math.min(0, clamp(opts.ratings?.[c.kind] ?? 0, -1, 1)),
  }
  if (auto) {
    parts.cut *= c.anchor < p.climaxEndBar ? .15 : cutFactor(a.sections, c.anchor, nA)
    if (p.lastWordEnd > endAMs) parts.cut = 0
  }
  if (c.length !== undefined) {
    // Привязка начала и конца одной фразы проверяется на общей шкале.
    const closes = p.phrasesA.has(c.anchor) || c.anchor === nA
    if (sync && closes && p.phrasesA.has(outBar) && p.phrasesB.has(c.entry) &&
        p.phrasesB.has(c.entry + shape.bars * p.beatRatio)) parts.phrases = 1
    const speech = p.lastWordEnd > outMs && p.firstWord !== undefined && p.firstWord < inMs + usedB
    // Три варианта длины в настройках сохраняют порядок. Более плотный участок
    // требует меньше времени, спокойная пара позволяет длинное раскрытие.
    const scale = opts.lengthSec <= 6 ? .5 : opts.lengthSec >= 16 ? 2 : 1
    // Для спокойной пары целое вступление поверх целого аутро важнее типовой длины.
    const whole = sync && closes && p.phrasesA.get(outBar) === 'outro' && p.phrasesB.get(c.entry) === 'intro' &&
      p.phrasesB.has(c.entry + shape.bars * p.beatRatio)
    const target = speech ? 2 * scale : facts.calm ? (whole ? shape.bars : 8 * scale) : p.base
    const fit = 1 / (1 + Math.abs(Math.log2(shape.bars / target)))
    const kind = facts.calm && c.kind === 'bass' ? parts.fit * .6 : parts.fit
    parts.fit = kind * .45 + fit * .55
  }
  if (tight) parts.fit = c.kind === 'filter' ? 1 : c.kind === 'smooth' ? 0 : parts.fit
  const result: TransitionPlan = {
    kind: c.kind,
    sync,
    bars: shape.bars,
    outMs: round(outMs, 1),
    endAMs: round(endAMs, 1),
    inMs: round(inMs, 1),
    inAtBar: shape.inAtBar,
    tempoA: round(p.tempoA, 2),
    tempoB: round(p.tempoB, 2),
    beatRatio: p.beatRatio,
    shift: key.match.shift,
    gainDb: p.gainDb,
    cutOutMs: Math.round(cutOutMs),
    cutInMs: Math.round(cutInMs),
    score: 0,
    parts,
  }
  if (p.vocalPickup) result.vocalPickup = true
  if (auto && sync && c.kind === 'bass') {
    const swap = bassTransfer(a, b, outBar, c.entry, shape.bars, p.beatRatio)
    if (swap !== undefined) result.bassSwapBar = swap
  }
  if (auto && c.kind === 'smooth' && shape.bars >= 2 && p.lastWordEnd > outMs) {
    const end = (p.lastWordEnd - outMs) / barMs(a)
    const word = p.firstWord === undefined ? Infinity : (p.firstWord - inMs) / (ratio * barMs(b))
    // Не приглушаем первое слово B, когда ему уже тесно. У такой пары остаётся обычный план.
    if (end >= .25 && end + .25 <= Math.min(shape.bars, word)) result.phraseEndBar = end
  }
  if (auto && c.kind === 'drop' && sync && facts.dropB && c.anchor >= 2 &&
      a.bars.energy[c.anchor - 1] <= .08 && a.bars.energy[c.anchor - 2] >= .35 &&
      b.bars.energy[c.entry] >= .55 && b.bars.onsets[c.entry] >= .45 && p.lastWordEnd <= endAMs - barMs(a)) {
    result.naturalBreak = true
  }
  if (auto && p.voice.a.length && p.voice.b.length) {
    const conflict = vocalOverlap(result, p.voice, barMs(a), barMs(b), opts.heldTempo)
    parts.vocal = 1 - p.voiceWeight * (1 - 1 / (1 + 2 * conflict))
  }
  const total = (Object.keys(WEIGHTS) as ScorePart[]).reduce((s, k) => s + WEIGHTS[k] * parts[k], 0)
  result.score = round(total / WEIGHT_SUM, 4)
  return result
}

const KIND_ORDER = new Map(BLEND_KINDS.map((k, i) => [k, i]))

function byScore(x: TransitionPlan, y: TransitionPlan): number {
  return (
    y.score - x.score ||
    (KIND_ORDER.get(x.kind) ?? 0) - (KIND_ORDER.get(y.kind) ?? 0) ||
    y.outMs - x.outMs ||
    x.inMs - y.inMs
  )
}

// Для длинного несинхронного плавного стыка. Подавляем избыток мощности,
// не усиливая паузы и фон. Ограничение в 6 дБ и плавный возврат на краях.
export function balanceAmbient(p: TransitionPlan, a: BlendAnalysis, b: BlendAnalysis): TransitionPlan {
  const left = a.localLufs, right = b.localLufs
  const seconds = p.bars * 240 / p.tempoA
  if (p.kind !== 'smooth' || p.sync || p.phraseEndBar != null || p.inAtBar ||
      !left?.length || !right?.length || !Number.isFinite(seconds) || seconds < 8) return p
  const size = Math.min(64, Math.ceil(seconds))
  const spanA = p.endAMs - p.outMs, spanB = p.bars * (p.tempoB / p.tempoA) * barMs(b)
  const at = (bins: number[], ms: number) => bins[Math.floor(ms / 1000)]
  const start = at(left, p.outMs), finish = at(right, p.inMs + spanB - .01)
  const good = (x: number) => Number.isFinite(x) && x > -60 && x < 12
  if (!good(start) || !good(finish)) return p
  const trim = [1]
  for (let i = 1; i < size; i++) {
    const t = i / size
    const x = at(left, p.outMs + spanA * t) - Math.max(0, p.gainDb) * t
    const y = at(right, p.inMs + spanB * t) + Math.min(0, p.gainDb) * (1 - t)
    if (!good(x) || !good(y)) return p
    const weight = Math.sin(t * Math.PI / 2) ** 2
    const mixed = 10 * Math.log10((1 - weight) * 10 ** (x / 10) + weight * 10 ** (y / 10))
    const target = start + (finish - start) * t
    trim.push(10 ** (clamp(target - mixed, -6, 0) / 20))
  }
  trim.push(1)
  return { ...p, ambientTrim: trim }
}

// Работаем только с надёжными метками ведущего голоса. В противолежащей
// деке ищем долю верхних атак в суммарном потоке, отдельно от общей плотности.
export function protectVoice(p: TransitionPlan, a: BlendAnalysis, b: BlendAnalysis, opts: PlanOpts): TransitionPlan {
  if (p.inAtBar || p.bars < 2 || p.bars > 32 || !['smooth', 'filter', 'bass'].includes(p.kind)) return p
  const av = reliableSpans(opts.vocalsA, a.durationMs)
  const bv = reliableSpans(opts.vocalsB, b.durationMs)
  if (!av.length && !bv.length) return p
  const active = (lines: typeof av, start: number, length: number) =>
    lines.some(s => s.role === 'main' && s.startMs < start + length && s.endMs > start)
  function hats(track: BlendAnalysis, ms: number) {
    const index = Math.floor(((ms - track.firstBeatMs) / track.beatMs - track.downbeat) / 4)
    const high = track.bars.highAttack?.[index] ?? 0
    return high >= .35 && high <= 1 && track.bars.onsets[index] >= .45 && track.bars.energy[index] >= .15
  }
  const stepA = barMs(a) / 4
  const stepB = (p.sync ? p.beatRatio : p.tempoB / p.tempoA) * barMs(b) / 4
  const left = [0], right = [0]
  for (let i = 1; i < p.bars * 4; ++i) {
    const ams = p.outMs + stepA * i, bms = p.inMs + stepB * i
    const va = active(av, ams - stepA / 2, stepA), vb = active(bv, bms - stepB / 2, stepB)
    left.push(!va && vb && hats(a, ams) ? -4.5 : 0)
    right.push(!vb && va && hats(b, bms) ? -4.5 : 0)
  }
  if (left.some(Boolean)) p = { ...p, highTrimA: [...left, 0] }
  if (right.some(Boolean)) p = { ...p, highTrimB: [...right, 0] }
  return p
}

/** Лучшие варианты A → B. Выбранный момент имеет приоритет, затем обычная оценка. */
export function plan(a: BlendAnalysis, b: BlendAnalysis, opts: PlanOpts): TransitionPlan[] {
  if (![a.bpm, b.bpm, a.beatMs, b.beatMs, a.durationMs, b.durationMs, opts.rateA, opts.rateB].every(
    (v) => Number.isFinite(v) && v > 0,
  )) return []
  const p = pairOf(a, b, opts)
  const cutMs = Math.max(0, Number.isFinite(opts.cutSec) ? opts.cutSec : 0) * 1000
  const rankTiming = timingRank(a, b, opts)
  const kinds = kindsFor(opts.type, p.syncOk)
  // «Начать за N с» сдвигает только конец A: окно якорей A расширяется до N секунд плюс длина перехода,
  // а сколько можно пропустить у начала B, по-прежнему решает «Можно срезать».
  const wanted = requestedStartMs(a, opts)
  const anchorCutMs = wanted === undefined ? cutMs
    : Math.max(cutMs, a.endMs - wanted + Math.max(...kinds.map((k) => shapeOf(k, p.base).bars)) * barMs(a))
  const anchors = anchorsOf(a, anchorCutMs)
  const entries = p.vocalPickup ? [0] : entriesOf(b, cutMs)
  const adaptive = opts.type === 'auto' && opts.timing?.mode === 'auto' && a.version >= 2 && b.version >= 2
  type Ranked = { plan: TransitionPlan; rank?: TimingRank }
  const byRank = (x: Ranked, y: Ranked) => {
    if (x.rank && y.rank) return x.rank.distance - y.rank.distance || byScore(x.plan, y.plan)
    if (x.rank || y.rank) return x.rank ? -1 : 1
    return byScore(x.plan, y.plan)
  }
  const choices = new Map<string, Ranked>()
  for (const kind of kinds) {
    const nominal = shapeOf(kind, p.base).bars
    // У фильтра и баса есть огибающие за два такта до конца. На одном такте
    // оставляем только плавный переход. Эхо и дроп со своей формой и хвостом.
    const lengths: (number | undefined)[] = adaptive && OVERLAP_KINDS.has(kind)
      ? [...new Set([nominal, ...(kind === 'smooth' ? [1] : []), 2, 4, 8, 16])] : [undefined]
    for (const length of lengths) for (const anchor of anchors) {
      for (const entry of entries) {
        const t = evaluate(p, { kind, anchor, entry, length })
        if (!t) continue
        // Поздний фильтр звучит с последних 1¼ такта. Разная длина ожидания
        // перед тем же стыком не должна занимать несколько мест в сравнении.
        const late = length !== undefined && kind === 'filter' && t.inAtBar > 0
        const id = late ? `filter:late:${t.endAMs}:${t.inMs}` : `${t.kind}:${t.outMs}:${t.inMs}`
        const rank = rankTiming?.(t, entry)
        const option = { plan: rank?.reason ? { ...t, timingReason:rank.reason } : t, rank }
        const prior = choices.get(id)
        if (!prior || (late ? t.bars < prior.plan.bars : byRank(option,prior) < 0)) choices.set(id,option)
      }
    }
  }
  const out = [...choices.values()].sort(byRank)
  const finish = (x: Ranked) => adaptive
    ? protectVoice(balanceAmbient(x.plan, a, b), a, b, opts) : x.plan
  if (adaptive && out.length > TOP_PLANS) {
    // В «Другом моменте» оставляем по одному лучшему для доступных длин,
    // затем заполняем оставшиеся места по исходной оценке без повторов.
    const selected = new Set(out.slice(0, 3))
    for (const length of [1,2,4,8,16]) {
      const item = out.find(x => x.plan.bars === length && x.plan.inAtBar === 0)
      if (item) selected.add(item)
    }
    for (const item of out) {
      if (selected.size === TOP_PLANS) break
      selected.add(item)
    }
    return out.filter(item => selected.has(item)).map(finish)
  }
  return out.slice(0, TOP_PLANS).map(finish)
}

/** `reason` пуст — план ранжирован по выбранному моменту, но не попал ни в один из них. */
interface TimingRank { reason?: BlendTimingReason; distance: number }
type Ranker = (plan: TransitionPlan, entry: number) => TimingRank | undefined

/** Позиция A (мс записи), с которой просили начать переход при «Начать за N с»; иначе `undefined`. */
function requestedStartMs(a: BlendAnalysis, opts: PlanOpts): number | undefined {
  const timing = opts.timing
  if (timing?.mode !== 'startBefore' || !a.gridStable || !Number.isFinite(timing.seconds) || timing.seconds <= 0) return
  // Секунды — время воспроизведения: на скорости A они длиннее или короче в записи.
  return clamp(a.endMs - timing.seconds * 1000 * opts.rateA, a.startMs, a.endMs)
}

/** Попал ли план в выбранный момент: не дальше такта A от него (такты A — шаг, ближе не бывает). */
const REQUESTED_SLACK_MS = 1

function timingRank(a: BlendAnalysis, b: BlendAnalysis, opts: PlanOpts): Ranker | undefined {
  const wantedMs = requestedStartMs(a, opts)
  if (wantedMs !== undefined) {
    // Ранжируем по близости к выбранному моменту; если ближайший план не попал в него (не влез в трек),
    // причина — та, что у плана на самом деле (после вокала, до затухания или никакой).
    const tail = tailRank(a, b, opts)
    return (plan, entry) => {
      const distance = Math.abs(plan.outMs - wantedMs)
      if (distance <= barMs(a) + REQUESTED_SLACK_MS) return { reason: 'requestedStart', distance }
      const actual = tail?.(plan, entry)
      return { reason: actual?.reason, distance }
    }
  }
  if (opts.timing?.mode !== 'auto') return
  return tailRank(a, b, opts)
}

/** Автоматический момент по хвосту A: после последнего вокала или до затухания. */
function tailRank(a: BlendAnalysis, b: BlendAnalysis, opts: PlanOpts): Ranker | undefined {
  const tail = analyzeBlendTail(a, opts.vocalsA)
  if (!tail.coda && !tail.fadeStart) return
  const bEntries = rhythmicEntries(b)
  return (plan, entry) => {
    if (tail.vocalEnd && plan.outMs + plan.inAtBar * barMs(a) < tail.vocalEnd.atMs) return
    const ready = bEntries[entry]
    if (ready === undefined) return
    const ratio = plan.sync ? plan.beatRatio : (b.bpm * opts.rateB) / (a.bpm * opts.rateA)
    // Use a conservative latest point to require raw rhythm B. The audio envelopes still determine the audible transfer.
    const freeBars = plan.inAtBar > 0 ? 0 : plan.bars / 2
    if (ready - entry > freeBars * ratio) return
    if (tail.fadeStart && tail.lastBeat) {
      const transfer = plan.outMs + (plan.inAtBar > 0 ? plan.inAtBar : freeBars) * barMs(a)
      if (transfer <= tail.lastBeat.atMs && transfer <= tail.fadeStart.atMs && transfer >= tail.fadeStart.atMs - 2 * barMs(a)) {
        return { reason: 'beforeFade', distance: tail.fadeStart.atMs - transfer }
      }
    }
    const coda = tail.coda
    if (coda && plan.outMs >= coda.startMs && plan.endAMs <= coda.endMs) {
      return { reason: 'afterVocal', distance: Math.abs(plan.outMs - (coda.startMs + 2 * barMs(a))) }
    }
  }
}
