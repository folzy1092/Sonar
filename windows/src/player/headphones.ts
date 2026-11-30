// Коррекция наушников AutoEq (docs/PACK_2.md §2): модель выбирают в Звук → «Наушники», сервер отдаёт разобранный
// `ParametricEQ.txt` (`GET /api/eq/headphones/{id}`), здесь — чистая часть: проверка ответа, подпись, отклик фильтров
// для графика. Звучит отдельной ступенью ДО своего эквалайзера: предусиление (GainNode) → полосы BiquadFilter
// (`peaking` / `lowshelf` / `highshelf`) — `HeadphoneStage`. Полки Web Audio идут с наклоном S = 1 (Q у них не
// задаётся) — график считает так же. Порт на iPhone — `ios/Sonar/Playback/HeadphoneEQ.swift`, общий пример —
// `headphones.fixture.json` (отклик в дБ на одних частотах).

export type HeadphoneFilterType = 'PK' | 'LSC' | 'HSC'

export interface HeadphoneFilter {
  type: HeadphoneFilterType
  fc: number
  q: number
  gain_db: number
}

/** Настройка `audio.headphones` (только это устройство): модель и её коррекция. */
export interface HeadphoneProfile {
  id: string
  name: string
  /** Кто мерил: oratory1990, crinacle, Rtings… */
  source: string
  form?: string
  preamp_db: number
  filters: HeadphoneFilter[]
}

/** Строка поиска `GET /api/eq/headphones?q=`. */
export interface HeadphoneHit {
  id: string
  name: string
  source: string
  form: string
}

export const MAX_FILTERS = 20
const TYPES: readonly HeadphoneFilterType[] = ['PK', 'LSC', 'HSC']

const num = (x: unknown, lo: number, hi: number): number | null => (typeof x === 'number' && Number.isFinite(x) && x >= lo && x <= hi ? x : null)

/** Ответ сервера (или сохранённая настройка) → профиль; что-то не так — null (коррекция не включится). */
export function parseProfile(v: unknown): HeadphoneProfile | null {
  if (!v || typeof v !== 'object') return null
  const o = v as Record<string, unknown>
  const preamp = num(o.preamp_db, -30, 10)
  if (typeof o.id !== 'string' || typeof o.name !== 'string' || typeof o.source !== 'string' || preamp === null || !Array.isArray(o.filters)) return null
  const filters: HeadphoneFilter[] = []
  for (const f of o.filters.slice(0, MAX_FILTERS)) {
    const x = f as Record<string, unknown>
    const type = TYPES.find((t) => t === x?.type)
    const fc = num(x?.fc, 10, 24000)
    const q = num(x?.q, 0.05, 20)
    const gain = num(x?.gain_db, -30, 30)
    if (!type || fc === null || q === null || gain === null) return null
    filters.push({ type, fc, q, gain_db: gain })
  }
  if (!filters.length) return null
  return { id: o.id, name: o.name, source: o.source, form: typeof o.form === 'string' ? o.form : undefined, preamp_db: preamp, filters }
}

export const biquadType = (t: HeadphoneFilterType): BiquadFilterType => (t === 'PK' ? 'peaking' : t === 'LSC' ? 'lowshelf' : 'highshelf')

interface Coefs {
  b0: number
  b1: number
  b2: number
  a0: number
  a1: number
  a2: number
}

/** Коэффициенты RBJ (Audio EQ Cookbook) — те же формулы, что у BiquadFilterNode и `Biquad` на iPhone. */
export function coefficients(f: HeadphoneFilter, sampleRate: number): Coefs {
  const a = Math.pow(10, f.gain_db / 40)
  const w0 = (2 * Math.PI * f.fc) / sampleRate
  const cosw = Math.cos(w0)
  if (f.type === 'PK') {
    const alpha = Math.sin(w0) / (2 * f.q)
    return { b0: 1 + alpha * a, b1: -2 * cosw, b2: 1 - alpha * a, a0: 1 + alpha / a, a1: -2 * cosw, a2: 1 - alpha / a }
  }
  // полка с наклоном S = 1, как у Web Audio
  const alpha = (Math.sin(w0) / 2) * Math.SQRT2
  const k = 2 * Math.sqrt(a) * alpha
  if (f.type === 'LSC') {
    return {
      b0: a * (a + 1 - (a - 1) * cosw + k),
      b1: 2 * a * (a - 1 - (a + 1) * cosw),
      b2: a * (a + 1 - (a - 1) * cosw - k),
      a0: a + 1 + (a - 1) * cosw + k,
      a1: -2 * (a - 1 + (a + 1) * cosw),
      a2: a + 1 + (a - 1) * cosw - k,
    }
  }
  return {
    b0: a * (a + 1 + (a - 1) * cosw + k),
    b1: -2 * a * (a - 1 + (a + 1) * cosw),
    b2: a * (a + 1 + (a - 1) * cosw - k),
    a0: a + 1 - (a - 1) * cosw + k,
    a1: 2 * (a - 1 - (a + 1) * cosw),
    a2: a + 1 - (a - 1) * cosw - k,
  }
}

/** Усиление одного фильтра на частоте, дБ. */
export function filterDb(f: HeadphoneFilter, freq: number, sampleRate: number): number {
  const c = coefficients(f, sampleRate)
  const w = (2 * Math.PI * freq) / sampleRate
  const nr = c.b0 + c.b1 * Math.cos(w) + c.b2 * Math.cos(2 * w)
  const ni = -(c.b1 * Math.sin(w) + c.b2 * Math.sin(2 * w))
  const dr = c.a0 + c.a1 * Math.cos(w) + c.a2 * Math.cos(2 * w)
  const di = -(c.a1 * Math.sin(w) + c.a2 * Math.sin(2 * w))
  return 10 * Math.log10((nr * nr + ni * ni) / (dr * dr + di * di))
}

/** Отклик всей коррекции (предусиление + фильтры), дБ, на частотах `freqs`. */
export function responseDb(p: Pick<HeadphoneProfile, 'preamp_db' | 'filters'>, freqs: readonly number[], sampleRate = 48000): number[] {
  return freqs.map((f) => p.preamp_db + p.filters.reduce((sum, x) => sum + filterDb(x, f, sampleRate), 0))
}

/** n частот от `lo` до `hi` равномерно по логарифму — ось графика. */
export function logFreqs(n: number, lo = 20, hi = 20000): number[] {
  if (n < 2) return [lo]
  return Array.from({ length: n }, (_, i) => lo * Math.pow(hi / lo, i / (n - 1)))
}

/** Путь SVG графика: x 0…w по частоте (лог), y — дБ в ±`range` вокруг середины. */
export function curvePath(db: readonly number[], w: number, h: number, range = 12): string {
  if (!db.length) return ''
  const y = (v: number) => (h / 2) * (1 - Math.max(-range, Math.min(range, v)) / range)
  const step = db.length > 1 ? w / (db.length - 1) : 0
  return db.map((v, i) => `${i ? 'L' : 'M'}${(i * step).toFixed(1)} ${y(v).toFixed(1)}`).join(' ')
}

/** Подпись под моделью: чья коррекция и чьи измерения. */
export const captionKey = 'Коррекция AutoEq · измерения {source}'

/** Ступень коррекции в Web Audio: вход → предусиление → полосы → выход. Выключена — ровно (полосы на 0 дБ). */
export class HeadphoneStage {
  readonly input: GainNode
  readonly output: GainNode
  private bands: BiquadFilterNode[] = []

  constructor(private ctx: AudioContext) {
    this.input = ctx.createGain()
    this.output = ctx.createGain()
    this.input.connect(this.output)
  }

  /** profile = null или on = false — ступень пропускает звук как есть. */
  apply(profile: HeadphoneProfile | null, on: boolean) {
    const active = on && profile ? profile : null
    const want = active?.filters.length ?? 0
    if (want !== this.bands.length) this.rebuild(want)
    const t = this.ctx.currentTime
    this.input.gain.setTargetAtTime(active ? Math.pow(10, active.preamp_db / 20) : 1, t, 0.02)
    this.bands.forEach((b, i) => {
      const f = active!.filters[i]
      b.type = biquadType(f.type)
      b.frequency.setTargetAtTime(f.fc, t, 0.02)
      b.Q.setTargetAtTime(f.q, t, 0.02)
      b.gain.setTargetAtTime(f.gain_db, t, 0.02)
    })
  }

  private rebuild(n: number) {
    this.input.disconnect()
    for (const b of this.bands) b.disconnect()
    this.bands = Array.from({ length: n }, () => this.ctx.createBiquadFilter())
    let node: AudioNode = this.input
    for (const b of this.bands) {
      node.connect(b)
      node = b
    }
    node.connect(this.output)
  }
}
