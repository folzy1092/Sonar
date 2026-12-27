// Эквалайзер (скрин владельца 2026-11-14): 12 полос 32 Гц – 20 кГц, ±12 дБ, пресеты
// (свои — «+»). Правки звучат сразу, но пишутся только кнопкой «Сохранить» — одна кривая на все
// треки; закрыл без сохранения — вернулась сохранённая (решение владельца 2026-11-16). Звук идёт через
// цепочку BiquadFilter в Web Audio: источник → полосы → анализатор волны → выход.
import { EqDevices } from './eq-devices.svelte'
import { EqMonitor, attenuation, measureResponse } from './eq-monitor'
import { untrack } from 'svelte'
import { api } from '../lib/api'
import { settings } from '../lib/settings.svelte'

export const EQ_FREQS = [32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 12000, 16000, 20000] as const
export const EQ_MAX_DB = 12
export const freqLabel = (f: number) => (f >= 1000 ? `${f / 1000}k` : String(f))

export interface EqPreset {
  name: string
  gains: number[]
  builtin?: boolean
}

const flat = () => EQ_FREQS.map(() => 0)

export type EqGroup = 'enhance' | 'genres' | 'accents' | 'mine'

/** Вкладки пресетов (референс владельца 2026-11-16): Улучшение / Жанры / Акценты / Мои. */
export const EQ_GROUPS: { id: EqGroup; label: string }[] = [
  { id: 'enhance', label: 'Улучшение' },
  { id: 'genres', label: 'Жанры' },
  { id: 'accents', label: 'Акценты' },
  { id: 'mine', label: 'Мои' },
]

//            32   64  125  250  500   1k   2k   4k   8k  12k  16k  20k
const P = (name: string, gains: number[]): EqPreset => ({ name, gains, builtin: true })

export const PRESET_GROUPS: Record<Exclude<EqGroup, 'mine'>, EqPreset[]> = {
  enhance: [
    P('Hi-Fi', [2, 1.5, 0.5, 0, -0.5, 0, 0.5, 1.5, 2, 2.5, 2.5, 2]),
    P('Чёткость', [0, 0, -0.5, -1, 0, 1, 2.5, 3, 2.5, 2, 1.5, 1]),
    P('Тепло', [2.5, 3, 2.5, 1.5, 0.5, 0, -0.5, -1, -1.5, -2, -2, -2.5]),
    P('Простор', [1.5, 1, 0, -1, -1.5, -0.5, 0.5, 1.5, 2.5, 3, 3, 2.5]),
    P('Наушники', [3, 2.5, 1, 0, -0.5, -0.5, 0.5, 1, 0.5, 1, 1.5, 1]),
    P('Ноутбук', [-3, -1.5, 1, 2, 2, 1.5, 1, 1.5, 2, 1.5, 0.5, 0]),
    P('Ночь', [-1.5, -1, -0.5, 0, 0.5, 1, 1, 0, -1, -2, -2.5, -3]),
    P('Плотность', [3, 3, 2, 1, 0.5, 0.5, 1, 1.5, 1, 0.5, 0, 0]),
    P('Мягкость', [1, 1, 0.5, 0.5, 0, 0, -1, -2, -2.5, -2.5, -3, -3]),
  ],
  genres: [
    P('Рок', [4, 3, 2, 0.5, -1, -0.5, 1, 2.5, 3.5, 3.5, 3, 2.5]),
    P('Поп', [-1, 0, 1.5, 2.5, 3, 2, 0.5, 0, 0.5, 1, 1.5, 1]),
    P('Хип-хоп', [5, 4.5, 3, 1, -0.5, -1, 0.5, 1, 1.5, 1.5, 1, 0.5]),
    P('Электроника', [4.5, 4, 1.5, 0, -1, 0, -0.5, 1, 3, 4, 4, 3.5]),
    P('Фонк', [6, 5, 3, -0.5, -1.5, -1, 0.5, 2, 3, 2.5, 2, 1.5]),
    P('Лоу-фай', [2, 2.5, 2, 1, 0.5, 0, -1, -2, -3, -3.5, -4, -4]),
    P('Джаз', [2.5, 2, 1, 1.5, -1, -1, 0, 1, 2, 2.5, 2.5, 2]),
    P('Классика', [3, 2.5, 2, 1, -0.5, -1, -1, 0, 1.5, 2.5, 3, 3]),
    P('Акустика', [2, 2, 1.5, 0.5, 1, 1, 1.5, 2, 1.5, 1, 0.5, 0]),
  ],
  accents: [
    P('Басы', [7, 6, 5, 3, 1, 0, 0, 0, 0, 0, 0, 0]),
    P('Суб-бас', [8, 6, 2.5, 0, -0.5, 0, 0, 0, 0, 0, 0, 0]),
    P('Вокал', [-2, -2, -1, 0, 2, 4, 4, 3, 1, 0, -1, -1]),
    P('Средние', [-1.5, -1, 0.5, 2, 3, 3, 2, 0.5, -0.5, -1, -1, -1.5]),
    P('Высокие', [0, 0, 0, 0, 0, 0, 1, 2, 4, 5, 6, 6]),
    P('Громче', [4, 3, 1, 0, -1, -1, 0, 1, 2, 3, 4, 4]),
    P('Голос', [-4, -3, -1.5, 0, 1.5, 3, 3.5, 3, 1.5, 0, -1, -2]),
    P('Без резкости', [0, 0, 0, 0, 0, -0.5, -1.5, -3, -2, -1, -0.5, 0]),
    P('Нейтральный', flat()),
  ],
}

/** Все встроенные пресеты одним списком (для «какой пресет сейчас»). */
export const builtinPresets: EqPreset[] = Object.values(PRESET_GROUPS).flat()

export const clampDb = (v: number) => Math.round(Math.max(-EQ_MAX_DB, Math.min(EQ_MAX_DB, v)) * 10) / 10

function valid(g: unknown): g is number[] {
  return Array.isArray(g) && g.length === EQ_FREQS.length && g.every((x) => typeof x === 'number' && Number.isFinite(x))
}

class Equalizer {
  gains = $state<number[]>(flat())
  /** Переключатель «Эквалайзер»: выключен — звучит ровно, кривая сохраняется (`audio.eq_enabled`). */
  enabled = $state(true)
  userPresets = $state<EqPreset[]>([])
  /** Снимок трека или общая кривая. В него не попадают сессия, выход и примерка. */
  saved = $state<number[]>(flat())
  /** У трека свой звук («Для этого трека» в меню скорости): кривая — его, «Сохранить» пишет в трек. */
  trackMode = $state(false)
  /** Общая кривая, пока звучит кривая трека. */
  private globalSaved = $state<number[]>(flat())
  private trackChoice = $state<boolean | null>(null)
  private trackHasCurve = $state(false)
  readonly trackPreference = $derived(this.trackMode && this.trackHasCurve ? this.saved : null)
  session = $state.raw<number[] | null>(null)
  readonly devices = new EqDevices(reset => {
    if (reset) {
      this.session = null
      this.trackChoice = null
    }
    this.restore()
  })
  // Старый трек только со скоростью наследует звук сессии/выхода. Без них сохраняем
  // прежнее поведение: запись из окна эквалайзера относится к этому треку.
  readonly trackActive = $derived(this.trackMode &&
    (this.trackChoice ?? (this.trackHasCurve || (!this.session && !this.devices.active))))
  readonly effective = $derived(this.trackActive ? this.saved :
    this.session ?? this.devices.gains ?? (this.trackMode ? this.globalSaved : this.saved))

  useTrackEq(on: boolean) {
    if (!this.trackMode) return
    this.trackChoice = on
    this.restore()
  }

  useSession(on: boolean) {
    this.session = on ? $state.snapshot(this.gains) : null
    this.restore()
  }

  revision = $state(0)
  private restore() {
    this.revision++
    this.set(this.effective)
  }
  /** Кривая «на примерке»: правки звучат сразу, но пока не нажата «Сохранить» — не пишутся. */
  dirty = $derived(this.gains.some((g, i) => Math.abs(g - this.effective[i]) >= 0.05))

  presets = $derived([...this.userPresets, ...builtinPresets])
  /** Имя пресета, с которым совпадает текущая кривая. */
  activePreset = $derived(this.presets.find((p) => p.gains.every((g, i) => Math.abs(g - this.gains[i]) < 0.05))?.name ?? null)

  /** «Сохранить» в режиме трека — запись звука трека (ставит `tempo.svelte.ts`). */
  onTrackSave: (() => void) | null = null

  private filters: BiquadFilterNode[] = []
  monitor = $state.raw<EqMonitor>()
  response = $state.raw<ReturnType<typeof measureResponse>>()
  private compensate = false
  private normalized = false
  updateHeadroom(compensate: boolean, normalized: boolean) {
    this.compensate = compensate
    this.normalized = normalized
    this.apply()
  }
  private band(ctx: BaseAudioContext, f: number, i: number) {
    const b = ctx.createBiquadFilter()
    b.type = i === 0 ? 'lowshelf' : i === EQ_FREQS.length - 1 ? 'highshelf' : 'peaking'
    b.frequency.value = f
    b.Q.value = 1.1
    b.gain.value = this.enabled ? this.gains[i] : 0
    return b
  }
  private profileWatchStarted = false
  private readonly profileKeys = new Set<string>()

  private applyGlobalCurve(value: unknown) {
    const general = valid(value) ? value.map(clampDb) : flat()
    if (this.trackMode) this.globalSaved = general
    if (!this.trackHasCurve) this.saved = general
    if (!this.session && !this.devices.active && !(this.trackActive && this.trackHasCurve)) this.restore()
  }

  private profileSettings() {
    const use = (key: string, set: (value: unknown) => void) => {
      const overriding = settings.hasProfileOverride(key)
      const wasOverridden = this.profileKeys.has(key)
      if (overriding) this.profileKeys.add(key)
      else this.profileKeys.delete(key)
      if (overriding || wasOverridden) {
        const value = settings.effectiveValue(key)
        untrack(() => set(value))
      }
    }
    use('audio.eq_enabled', value => { this.enabled = typeof value === 'boolean' ? value : true; this.apply() })
    use('audio.eq', value => this.applyGlobalCurve(value))
    use('audio.eq_presets', value => {
      this.userPresets = Array.isArray(value) ? value.filter(p => typeof p?.name === 'string' && valid(p.gains)) : []
    })
  }

  /** Цепочка фильтров между `input` и `output` (вызывает плеер). */
  connect(ctx: AudioContext, input: AudioNode, output: AudioNode) {
    this.monitor?.end()
    this.filters = EQ_FREQS.map((f,i) => f < ctx.sampleRate / 2 ? this.band(ctx,f,i) : null)
      .filter((b): b is BiquadFilterNode => !!b)
    let node: AudioNode = input
    for (const b of this.filters) node = node.connect(b)
    this.monitor = new EqMonitor(ctx, input, node, output)
    this.apply()
  }

  private apply() {
    const ctx = this.filters[0]?.context
    if (!ctx) return
    // Суммируем целевую АЧХ на частоте устройства. У рабочих узлов сейчас
    // ещё идёт сглаживание, чтение их gain здесь дало бы предыдущий пресет.
    const reference = this.filters.map((b,i) => {
      b.gain.setTargetAtTime(this.enabled ? this.gains[i] : 0, ctx.currentTime, 0.03)
      return this.band(ctx,EQ_FREQS[i],i)
    })
    this.response = measureResponse(reference,ctx.sampleRate)
    this.monitor?.end(attenuation(this.response.peak,this.enabled && this.compensate,this.normalized))
  }

  setEnabled(on: boolean) {
    if (settings.editProfileOverride('audio.eq_enabled', on)) return
    this.enabled = on
    this.apply()
    void api.setSetting('audio.eq_enabled', on).catch(() => {})
  }

  async load() {
    if (!this.profileWatchStarted) {
      this.profileWatchStarted = true
      $effect.root(() => { $effect(() => this.profileSettings()) })
    }
    try {
      const [cur, presets, on] = await Promise.all([
        api.getSetting<number[]>('audio.eq'),
        api.getSetting<{ name: string; gains: number[] }[]>('audio.eq_presets'),
        api.getSetting<boolean>('audio.eq_enabled'),
      ])
      if (!settings.hasProfileOverride('audio.eq_enabled') && typeof on === 'boolean') { this.enabled = on; this.apply() }
      if (!settings.hasProfileOverride('audio.eq_presets') && Array.isArray(presets)) this.userPresets = presets.filter(p => typeof p?.name === 'string' && valid(p.gains))
      if (!settings.hasProfileOverride('audio.eq')) this.applyGlobalCurve(cur)
    } catch {
      // вне приложения — ровная кривая
    }
  }

  /** Новая кривая на примерку: звучит сразу, не сохраняется. */
  set(gains: number[]) {
    this.gains = gains.map(clampDb)
    this.apply()
  }

  setBand(i: number, db: number) {
    const g = this.gains.slice()
    g[i] = clampDb(db)
    this.set(g)
  }

  /** Сохранение касается только выбранного слоя, даже если у трека свой темп. */
  save() {
    const g = $state.snapshot(this.gains)
    if (this.trackActive) {
      this.trackHasCurve = true
      this.saved = g
      this.onTrackSave?.()
    } else if (this.session) this.session = g
    else if (this.devices.active) return this.devices.save(this.devices.active, g)
    else if (!settings.editProfileOverride('audio.eq', g)) {
      if (this.trackMode) this.globalSaved = g
      if (!this.trackHasCurve) this.saved = g
      void api.setSetting('audio.eq', g).catch(() => {})
    }
    return true
  }

  /** Кривая трека (null — общая): звучит и сохраняется для трека. */
  useTrack(gains: number[] | null) {
    if (!this.trackMode) this.globalSaved = $state.snapshot(this.saved)
    this.trackMode = true
    this.trackChoice = null
    this.trackHasCurve = valid(gains)
    this.saved = valid(gains) ? gains.map(clampDb) : this.globalSaved.slice()
    this.restore()
  }

  /** Трек без своего звука — снова общая кривая. */
  useGlobal() {
    if (!this.trackMode) return
    this.trackMode = false
    this.trackChoice = null
    this.trackHasCurve = false
    this.saved = this.globalSaved.slice()
    this.restore()
  }

  /** Закрыли эквалайзер без сохранения — звучит снова сохранённая кривая. */
  discard() {
    if (this.dirty) this.set(this.effective)
  }

  addPreset(name: string) {
    const n = name.trim()
    if (!n) return
    const list = this.userPresets.filter((p) => p.name !== n)
    this.userPresets = [{ name: n, gains: $state.snapshot(this.gains) }, ...list]
    this.savePresets()
  }

  removePreset(name: string) {
    this.userPresets = this.userPresets.filter((p) => p.name !== name)
    this.savePresets()
  }

  private savePresets() {
    const presets = $state.snapshot(this.userPresets)
    if (!settings.editProfileOverride('audio.eq_presets', presets)) void api.setSetting('audio.eq_presets', presets).catch(() => {})
  }
}

export const eq = new Equalizer()
