// Скорость, тон и реверб (меню у кнопки-часов, решение владельца 2026-11-16): готовые значения
// ×0.8 … ×1.35, ползунок скорости 0.5–2× с шагом 0.01, тон −12…+12 полутонов, «Связать тон со
// скоростью» (как slowed / sped up: тон едет вместе с темпом), «Сохранять между треками» (иначе на
// новом треке — снова 1×), реверб 0–100 %. Звук — `player.svelte.ts` `applySpeed` и `effects.ts`.
// «Для этого трека» (решение владельца 2026-11-22): скорость, тон, реверб и кривая эквалайзера
// запоминаются для одного трека (`track_prefs.sound_json`, синк `track_pref`), остальные треки — по общим.
import { untrack } from 'svelte'
import { api, type TrackSound } from '../lib/api'
import { importScopeEpoch } from '../lib/import-scope'
import { settings } from '../lib/settings.svelte'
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

const TEMPO_KEY = 'player.tempo'
const SPACE_KEY = 'audio.space'
function storedTempo(value: unknown, legacy: unknown): Saved {
  const s = value && typeof value === 'object' ? value as Partial<Saved> : null
  return {
    rate: typeof s?.rate === 'number' ? clampRate(s.rate) : legacy === 'slowed' ? 0.8 : legacy === 'speed' ? 1.25 : 1,
    pitch: typeof s?.pitch === 'number' ? clampPitch(s.pitch) : 0,
    linked: typeof s?.linked === 'boolean' ? s.linked : true,
    keep: typeof s?.keep === 'boolean' ? s.keep : true,
    reverb: typeof s?.reverb === 'number' && s.reverb > 0 ? Math.min(1, s.reverb) : 0.35,
    reverbOn: typeof s?.reverbOn === 'boolean' ? s.reverbOn : typeof s?.reverb === 'number' && s.reverb > 0,
  }
}

type DeferredSoundSave = {
  scope: number
  ref: string | null
  track?: TrackSound
  tempo?: { value: Saved; revision: number; manual: boolean }
  space?: { value: number; revision: number; manual: boolean }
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
  private pending: DeferredSoundSave | null = null
  private tempoFromProfile = false
  private spaceFromProfile = false
  private loaded = false
  /** Общие скорость, тон и реверб, пока звучат трековые. */
  private general: Mix | null = null

  constructor() {
    eq.onTrackSave = () => this.save([], false, true)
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
      this.save([], false, true)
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

  private adoptGlobal(tempo?: Saved, space?: number) {
    const old = this.perTrack && this.general ? this.general : this.mix()
    const next = { ...old, ...tempo, space: space ?? old.space }
    if (space !== undefined && space > 0) this.spaceLast = space
    if (tempo) this.keep = tempo.keep
    // Override the general defaults, never the active track-specific effects.
    if (this.perTrack) this.general = next
    else this.put(next)
  }

  private syncProfileSettings() {
    const tempoActive = settings.hasProfileOverride(TEMPO_KEY)
    const spaceActive = settings.hasProfileOverride(SPACE_KEY)
    const tempo = tempoActive || this.tempoFromProfile
      ? storedTempo(settings.effectiveValue(TEMPO_KEY), settings.effectiveValue('player.speed_mode')) : undefined
    const space = spaceActive || this.spaceFromProfile ? clampSpace(settings.effectiveValue(SPACE_KEY)) : undefined
    this.tempoFromProfile = tempoActive
    this.spaceFromProfile = spaceActive
    if (tempo || space !== undefined) untrack(() => this.adoptGlobal(tempo, space))
  }

  async load() {
    if (this.loaded) return
    this.loaded = true
    void ownSound.load()
    $effect.root(() => { $effect(() => this.syncProfileSettings()) })
    try {
      const [s, legacy, space] = await Promise.all([
        api.getSetting<Partial<Saved>>(TEMPO_KEY),
        api.getSetting<string>('player.speed_mode'),
        api.getSetting<number>(SPACE_KEY),
      ])
      this.adoptGlobal(settings.hasProfileOverride(TEMPO_KEY) ? undefined : storedTempo(s, legacy),
        settings.hasProfileOverride(SPACE_KEY) ? undefined : clampSpace(space))
    } catch {
      // вне приложения — по умолчанию
    }
  }

  setRate(v: number) {
    this.rate = clampRate(v)
    this.save(['rate'])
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
    this.save([this.linked ? 'rate' : 'pitch'])
  }

  setLinked(on: boolean) {
    // отвязали — тон остаётся тем, что звучал, и дальше двигается сам
    const detach = !on && this.linked
    if (detach) this.pitch = clampPitch(linkedSemitones(this.rate))
    this.linked = on
    this.save(detach ? ['linked', 'pitch'] : ['linked'])
  }

  setKeep(on: boolean) {
    this.keep = on
    this.save(['keep'], false, false)
  }

  setReverb(v: number) {
    this.reverb = Math.round(Math.min(1, Math.max(0, v)) * 100) / 100
    this.save(['reverb'])
  }

  setReverbOn(on: boolean) {
    this.reverbOn = on
    const reset = on && this.reverb <= 0
    if (reset) this.reverb = 0.35
    this.save(reset ? ['reverbOn', 'reverb'] : ['reverbOn'])
  }

  /** Пространство 1…16. */
  setSpace(d: number) {
    const v = clampSpace(d)
    if (v > 0) this.spaceLast = v
    this.space = v
    this.save([], true)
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
    this.save(['rate', 'pitch', 'reverbOn'], true)
  }

  /** Не переносить трековый звук новому владельцу, в том числе при совпадении ref. */
  leaveAccount() {
    if (this.timer) clearTimeout(this.timer)
    this.timer = this.pending = null
    this.trackSoundGeneration++
    this.leaveTrack()
    this.lastRef = null
    this.hasTrack = false
  }

  /** Временная очередь комнаты не считается сменой личного трека. Возвращаем общие
   * настройки эффектов без сброса разового темпа и без записи в звук прежнего трека. */
  enterRoom() {
    this.trackSoundGeneration++
    this.leaveTrack()
    this.lastRef = null
    this.hasTrack = false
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
      this.save(['rate', 'pitch'], false, false, false)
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

  private save(keys: (keyof Saved)[], space = false, editTrack = true, manual = true) {
    // Don't let an in-flight track read overwrite a manual edit. Automatic 1× resets still allow the read.
    if (manual) this.trackSoundGeneration++
    const scope = importScopeEpoch(), ref = this.lastRef
    if (this.pending && (this.pending.scope !== scope || this.pending.ref !== ref)) {
      if (this.timer) clearTimeout(this.timer)
      this.timer = null
      this.flush()
    }
    const pending = this.pending ?? { scope, ref }
    const inTrack = this.perTrack && ref !== null
    if (inTrack && editTrack) pending.track = toSound(this.mix(), $state.snapshot(eq.trackPreference))
    else if (keys.length && (manual || !settings.hasProfileOverride(TEMPO_KEY))) {
      const revision = settings.profileValueRevision(TEMPO_KEY)
      const captured = { ...(inTrack && this.general ? this.general : this.mix()), keep: this.keep }
      const base = settings.hasProfileOverride(TEMPO_KEY) ? storedTempo(settings.normalValue(TEMPO_KEY), settings.normalValue('player.speed_mode')) : captured
      const draft = pending.tempo?.revision === revision ? pending.tempo.value : base
      // Save only controls the user actually edited over the ordinary baseline, never copy other imported values into it.
      const delta = Object.fromEntries(keys.map(key => [key, captured[key]]))
      const { rate, pitch, linked, keep, reverb, reverbOn } = { ...draft, ...delta }
      pending.tempo = { value: { rate, pitch, linked, keep, reverb, reverbOn }, revision, manual }
    }
    if (!inTrack && space) pending.space = { value: this.space, revision: settings.profileValueRevision(SPACE_KEY), manual }
    this.pending = pending
    if (this.timer) clearTimeout(this.timer)
    this.timer = setTimeout(() => { this.timer = null; this.flush() }, 250)
  }

  private flush() {
    const pending = this.pending
    this.pending = null
    if (!pending || pending.scope !== importScopeEpoch() || pending.ref !== this.lastRef) return
    if (pending.track && pending.ref) {
      ownSound.mark(pending.ref, true)
      void api.setTrackSound(pending.ref, pending.track).catch(() => {})
    }
    for (const [key, item] of [[TEMPO_KEY, pending.tempo], [SPACE_KEY, pending.space]] as const) {
      if (!item || item.revision !== settings.profileValueRevision(key)) continue
      if (item.manual && settings.editProfileOverride(key, item.value)) continue
      if (!item.manual && settings.hasProfileOverride(key)) continue
      void api.setSetting(key, item.value).catch(() => {})
    }
  }

}

export const tempo = new Tempo()
