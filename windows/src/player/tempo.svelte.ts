// Скорость, тон и реверб (меню у кнопки-часов, решение владельца 2026-11-16): готовые значения
// ×0.8 … ×1.35, ползунок скорости 0.5–2× с шагом 0.01, тон −12…+12 полутонов, «Связать тон со
// скоростью» (как slowed / sped up: тон едет вместе с темпом), «Сохранять между треками» (иначе на
// новом треке — снова 1×), реверб 0–100 %. Звук — `player.svelte.ts` `applySpeed` и `effects.ts`.
// «Для этого трека» (решение владельца 2026-11-22): скорость, тон, реверб и кривая эквалайзера
// запоминаются для одного трека (`track_prefs.sound_json`, синк `track_pref`), остальные треки — по общим.
import { api, type TrackSound } from '../lib/api'
import { importScopeEpoch } from '../lib/import-scope'
import { eq } from './eq.svelte'
import { ownSound } from '../lib/own-sound.svelte'
import { clampSpace, SPACE_DEFAULT, spaceLabel, withSpaceReverb } from './space'

export const SPEED_PRESETS = [0.8, 0.9, 1, 1.15, 1.25, 1.35] as const
export const SPEED_MIN = 0.5
export const SPEED_MAX = 2
export const PITCH_MIN = -12
export const PITCH_MAX = 12

/** Скорость в допустимых пределах, с точностью до сотых. */
export const clampRate = (v: number) => Math.round(Math.min(SPEED_MAX, Math.max(SPEED_MIN, v)) * 100) / 100
/** Тон в полутонах, с точностью до десятых. */
export const clampPitch = (v: number) => Math.round(Math.min(PITCH_MAX, Math.max(PITCH_MIN, v)) * 10) / 10
/** На сколько полутонов сдвигается тон, когда он связан со скоростью. */
export const linkedSemitones = (rate: number) => Math.round(12 * Math.log2(rate) * 10) / 10
/** Множитель частоты для сдвига в полутонах. */
export const pitchRatio = (semitones: number) => 2 ** (semitones / 12)

/** Подпись кнопки: «0.8×», «1.25×», «8D»; на 1× без эффектов — пусто (значок часов). */
export function badge(rate: number, pitch: number, reverb: number, space = 0): string {
  if (rate !== 1) return `${rate}×`
  if (pitch !== 0) return `${pitch > 0 ? '+' : ''}${pitch}`
  if (space > 0) return spaceLabel(space)
  if (reverb > 0) return 'Reverb'
  return ''
}

/** Полоса эквалайзера тише этого порога (дБ) — считай ровной. */
const EQ_FLAT_DB = 0.05

/**
 * Плашка «Свой звук · x0.85 · −2 st · Reverb · EQ»: только то, что отличается от обычного звука.
 * Тон, связанный со скоростью, отдельно не пишется — он уже в скорости. То же на iPhone
 * (`Core/Library/TrackSound.swift` `ownSoundParts`).
 */
export function ownSoundParts(s: Mix, eqGains: readonly number[] | null): string[] {
  const parts: string[] = []
  if (s.rate !== 1) parts.push(`x${s.rate}`)
  if (!s.linked && s.pitch !== 0) parts.push(`${s.pitch > 0 ? '+' : '−'}${Math.abs(s.pitch)} st`)
  if (s.space > 0) parts.push(spaceLabel(s.space))
  if (s.reverbOn) parts.push('Reverb')
  if (eqGains?.some((g) => Math.abs(g) >= EQ_FLAT_DB)) parts.push('EQ')
  return parts
}

/** Что звучит → звук трека: выключенный реверб — 0, пространство 0 — выключено. */
export function toSound(s: Pick<Mix, 'rate' | 'pitch' | 'linked' | 'reverb' | 'reverbOn'> & { space?: number }, eqGains: number[] | null): TrackSound {
  return {
    rate: clampRate(s.rate),
    pitch: clampPitch(s.pitch),
    linked: s.linked,
    reverb: s.reverbOn ? Math.round(Math.min(1, Math.max(0, s.reverb)) * 100) / 100 : 0,
    eq: eqGains ? eqGains.slice() : null,
    space: clampSpace(s.space ?? 0),
  }
}

/** Звук трека → состояние меню. Реверб 0 — выключен, а сила остаётся прежней (`keepReverb`). */
export function fromSound(s: TrackSound, keepReverb: number): Mix {
  return {
    rate: clampRate(s.rate),
    pitch: clampPitch(s.pitch),
    linked: s.linked,
    reverb: s.reverb > 0 ? Math.min(1, s.reverb) : keepReverb,
    reverbOn: s.reverb > 0,
    // старые записи без поля — без пространства
    space: clampSpace(s.space ?? 0),
  }
}

type Mix = Pick<Saved, 'rate' | 'pitch' | 'linked' | 'reverb' | 'reverbOn'> & { space: number }

interface Saved {
  rate: number
  pitch: number
  linked: boolean
  keep: boolean
  reverb: number
  reverbOn: boolean
}

class Tempo {
  rate = $state(1)
  /** Свой сдвиг тона (когда не связан со скоростью), полутоны. */
  pitch = $state(0)
  linked = $state(true)
  keep = $state(true)
  /** Сила реверба 0…1 — запоминается и при выключенном реверберации. */
  reverb = $state(0.35)
  /** Переключатель «Реверберация». */
  reverbOn = $state(false)
  /** Пространство 0…16 (0 — выкл), общая настройка `audio.space`. */
  space = $state(0)
  /** Какое D включится переключателем — последнее выбранное. */
  private spaceLast = SPACE_DEFAULT
  /** Что звучит: выключен — 0; пространство подмешивает свой реверб. */
  wet = $derived(withSpaceReverb(this.reverbOn ? this.reverb : 0, this.space))

  /** Тон, который звучит: связан — от скорости, иначе свой. */
  semitones = $derived(this.linked ? linkedSemitones(this.rate) : this.pitch)
  badge = $derived(badge(this.rate, this.linked ? 0 : this.pitch, this.reverbOn ? this.reverb : 0, this.space))
  /** Что-то настроено — кнопка в плеере подсвечена. */
  active = $derived(this.rate !== 1 || (!this.linked && this.pitch !== 0) || this.reverbOn || this.space > 0)

  /** У трека свой звук («Для этого трека»): правки пишутся в трек, а не в общие настройки. */
  perTrack = $state(false)
  /** Играющий трек есть — переключатель «Для этого трека» доступен. */
  hasTrack = $state(false)

  private lastRef: string | null = null
  private trackSoundGeneration = 0
  private timer: ReturnType<typeof setTimeout> | null = null
  private loaded = false
  /** Общие скорость, тон и реверб, пока звучат трековые. */
  private general: Mix | null = null

  constructor() {
    eq.onTrackSave = () => this.save()
  }

  private mix(): Mix {
    return { rate: this.rate, pitch: this.pitch, linked: this.linked, reverb: this.reverb, reverbOn: this.reverbOn, space: this.space }
  }

  private put(m: Mix) {
    this.rate = m.rate
    this.pitch = m.pitch
    this.linked = m.linked
    this.reverb = m.reverb
    this.reverbOn = m.reverbOn
    this.space = m.space
  }

  /** «Для этого трека»: включили — нынешний звук (и кривая эквалайзера) запоминается для трека;
   *  выключили — трек забывает свой звук и играет по общим настройкам. */
  setPerTrack(on: boolean) {
    const ref = this.lastRef
    if (!ref || on === this.perTrack) return
    if (on) {
      this.general = this.mix()
      this.perTrack = true
      eq.useTrack($state.snapshot(eq.saved))
      this.save()
    } else {
      this.trackSoundGeneration++
      this.leaveTrack()
      ownSound.mark(ref, false)
      void api.setTrackSound(ref, null).catch(() => {})
    }
  }

  /** Трек без своего звука: общие скорость, тон, реверб и кривая. */
  private leaveTrack() {
    if (!this.perTrack) return
    if (this.timer) {
      // недописанная правка трека — дописать сразу
      clearTimeout(this.timer)
      this.timer = null
      this.flush()
    }
    this.perTrack = false
    if (this.general) this.put(this.general)
    this.general = null
    eq.useGlobal()
  }

  /** Звук, который получит следующий трек без своего звука (сведение берёт его для B заранее): у трека
   *  со своим звуком — общие настройки, а не трековые; без «Сохранять для след. треков» — 1× и тон 0
   *  (как в `trackChanged`). */
  get nextSound(): { rate: number; pitch: number; linked: boolean } {
    const m = this.perTrack && this.general ? this.general : this.mix()
    return this.keep ? { rate: m.rate, pitch: m.pitch, linked: m.linked } : { rate: 1, pitch: 0, linked: m.linked }
  }

  /** Звук трека пришёл из базы — звучит он. */
  private enterTrack(s: TrackSound) {
    if (this.timer) {
      // общая правка (сброс к 1× на новом треке) ждёт записи — пусть уйдёт в общие, а не в трек
      clearTimeout(this.timer)
      this.timer = null
      this.flush()
    }
    if (!this.perTrack) this.general = this.mix()
    this.put(fromSound(s, this.general?.reverb ?? this.reverb))
    this.perTrack = true
    eq.useTrack(s.eq)
    // звук мог приехать синком — значок в списках подхватит его с первого же проигрывания
    if (this.lastRef) ownSound.mark(this.lastRef, true)
  }

  async load() {
    if (this.loaded) return
    this.loaded = true
    void ownSound.load()
    try {
      const [s, legacy, space] = await Promise.all([
        api.getSetting<Partial<Saved>>('player.tempo'),
        api.getSetting<string>('player.speed_mode'),
        api.getSetting<number>('audio.space'),
      ])
      this.space = clampSpace(space)
      if (this.space > 0) this.spaceLast = this.space
      if (s && typeof s === 'object') {
        if (typeof s.rate === 'number') this.rate = clampRate(s.rate)
        if (typeof s.pitch === 'number') this.pitch = clampPitch(s.pitch)
        if (typeof s.linked === 'boolean') this.linked = s.linked
        if (typeof s.keep === 'boolean') this.keep = s.keep
        if (typeof s.reverb === 'number' && s.reverb > 0) this.reverb = Math.min(1, s.reverb)
        if (typeof s.reverbOn === 'boolean') this.reverbOn = s.reverbOn
        else if (typeof s.reverb === 'number') this.reverbOn = s.reverb > 0
      } else if (legacy === 'slowed' || legacy === 'speed') {
        // старая кнопка по кругу: Slowed 0.8× / Sped up 1.25×
        this.rate = legacy === 'slowed' ? 0.8 : 1.25
      }
    } catch {
      // вне приложения — по умолчанию
    }
  }

  setRate(v: number) {
    this.rate = clampRate(v)
    this.save()
  }

  /** Тон. Связан со скоростью — двигается скорость (как у пластинки): −2 пт ≈ ×0.89. */
  setPitch(v: number) {
    if (this.linked) {
      const next = clampRate(pitchRatio(clampPitch(v)))
      // шаг питча 0.1 st мельче шага скорости 0.01 — сдвигаем скорость хотя бы на 0.01 в ту же сторону
      const dir = Math.sign(v - this.semitones)
      this.rate = next === this.rate && dir !== 0 ? clampRate(this.rate + dir * 0.01) : next
    } else {
      this.pitch = clampPitch(v)
    }
    this.save()
  }

  setLinked(on: boolean) {
    // отвязали — тон остаётся тем, что звучал, и дальше двигается сам
    if (!on && this.linked) this.pitch = clampPitch(linkedSemitones(this.rate))
    this.linked = on
    this.save()
  }

  setKeep(on: boolean) {
    this.keep = on
    this.save()
  }

  setReverb(v: number) {
    this.reverb = Math.round(Math.min(1, Math.max(0, v)) * 100) / 100
    this.save()
  }

  setReverbOn(on: boolean) {
    this.reverbOn = on
    if (on && this.reverb <= 0) this.reverb = 0.35
    this.save()
  }

  /** Пространство 1…16. */
  setSpace(d: number) {
    const v = clampSpace(d)
    if (v > 0) this.spaceLast = v
    this.space = v
    this.save()
  }

  /** Переключатель «Пространство»: включили — последнее выбранное D (сначала 8D); `cap` — больше нельзя
   *  (без Sonar Deep — 2D, иначе включилось бы закрытое 8D и не звучало бы ничего). */
  setSpaceOn(on: boolean, cap = Infinity) {
    this.setSpace(on ? Math.min(this.spaceLast, cap) : 0)
  }

  /** Всё как было: 1×, без сдвига, реверба и пространства. */
  reset() {
    this.rate = 1
    this.pitch = 0
    this.reverbOn = false
    this.space = 0
    this.save()
  }

  /** Новый трек: свой звук трека — звучит он; иначе общие настройки, а без «Сохранять между
   *  треками» скорость и тон возвращаются к 1×. */
  trackChanged(ref: string | null, savedSound?: TrackSound | null) {
    if (ref === this.lastRef) return
    const generation = ++this.trackSoundGeneration
    const account = importScopeEpoch()
    const first = this.lastRef === null
    if (!this.perTrack && this.timer) {
      clearTimeout(this.timer)
      this.timer = null
      this.flush()
    }
    this.leaveTrack()
    this.lastRef = ref
    this.hasTrack = ref !== null
    if (!first && !this.keep && (this.rate !== 1 || this.pitch !== 0)) {
      this.rate = 1
      this.pitch = 0
      this.save(false)
    }
    if (!ref) return
    if (savedSound !== undefined) {
      if (savedSound) this.enterTrack(savedSound)
      return
    }
    void api
      .trackSound(ref)
      .then((s) => {
        // Пока читали, могли сменить трек (даже A→B→A), профиль или вручную поправить звук.
        if (s && generation === this.trackSoundGeneration && account === importScopeEpoch()) this.enterTrack(s)
      })
      .catch(() => {})
  }

  private save(manual = true) {
    if (manual) this.trackSoundGeneration++
    if (this.timer) clearTimeout(this.timer)
    this.timer = setTimeout(() => {
      this.timer = null
      this.flush()
    }, 250)
  }

  /** Записать: у трека со своим звуком — в трек, иначе — в общие настройки. */
  private flush() {
    if (this.perTrack && this.lastRef) {
      ownSound.mark(this.lastRef, true)
      void api.setTrackSound(this.lastRef, toSound(this.mix(), $state.snapshot(eq.saved))).catch(() => {})
      // «Сохранять для след. треков» — общая настройка, она живёт и у трека со своим звуком
      if (this.general) {
        const { space, ...general } = this.general
        void api.setSetting('player.tempo', { ...general, keep: this.keep }).catch(() => {})
        void api.setSetting('audio.space', space).catch(() => {})
      }
      return
    }
    const s: Saved = { rate: this.rate, pitch: this.pitch, linked: this.linked, keep: this.keep, reverb: this.reverb, reverbOn: this.reverbOn }
    void api.setSetting('player.tempo', s).catch(() => {})
    void api.setSetting('audio.space', this.space).catch(() => {})
  }
}

export const tempo = new Tempo()
