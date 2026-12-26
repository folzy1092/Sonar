// Шторка сет-билдера (docs/PACK_2.md §1): открывается из панели выбора треков и меню плейлиста. Сначала
// досчитывает анализ сведения тем трекам, у кого его нет («Анализирую 7 из 23»), потом строит порядок
// (`set-builder.ts`) под выбранную кривую энергии. «Играть со сведением» — очередь в порядке сета и включённое
// Сведение, ⊕ «В мои плейлисты» — свой плейлист «Сет · <имя> (копия)» (COMMUNITY Э10).

import { api, type Track, type TrackSound } from '../../lib/api'
import { onLibraryScopeChange } from '../../lib/library-scope'
import { playableQueue } from '../../lib/local'
import { offline } from '../../lib/offline.svelte'
import { tempo } from '../tempo.svelte'
import { currentBlendSettings, ownSound } from './player-host'
import { pairNotes } from './pair-notes.svelte'
import { admittedSlots, anchorFits, energyOrder, gapOrder, rankInOrder } from './set-builder-slots'
import type { SetEnergy } from './set-builder-energy'
import { timeSet, type SetLength, type TimedSet } from './set-builder-time'
import { t } from '../../lib/i18n.svelte'
import { importStamp, saveToMine } from '../../lib/save-mine.svelte'
import { remoteFlags } from '../../lib/remote-flags.svelte'
import { deepReason, myQuotasOn, mySubscription } from '../../lib/my-subscription.svelte'
import { deepLocked } from '../../lib/subscription'
import { toast } from '../../lib/toast.svelte'
import { settings } from '../../lib/settings.svelte'
import { player } from '../player.svelte'
import type { BlendAnalysis } from './analysis'
import { blendAnalysis } from './analyze.svelte'
import { buildSet, type SetCurve, type SetInput, type SetResult } from './set-builder'

export const CURVE_TEXT: Record<SetCurve, string> = {
  flat: 'Ровно',
  rise: 'Разгон',
  wave: 'Волна',
  fall: 'На спад',
}

/** Строка сета для экрана: трек и что о нём знает анализ. */
export interface SetView {
  slot: string
  track: Track
  bpm: number | null
  key: number | null
  analyzed: boolean
  jump: boolean
}

/** Больше стольких треков сет не собирает: анализ качает каждый трек (Любимые на 2000 — часы трафика). */
export const SET_MAX = 100

interface Preview {
  result: SetResult
  timed: TimedSet | null
  minutes: SetLength
  curve: SetCurve
  energy: SetEnergy | null
  order?: string[]
  pins: ReadonlySet<string>
}

const inputOf = (ref: string, a?: BlendAnalysis | null): SetInput => ({
  ref, bpm: a?.bpm ?? null, key: a?.key ?? null, loudness: a?.loudness ?? null,
})

class SetBuilderStore {
  /** Открытая шторка: имя источника (плейлист, «Выбранное») и треки в порядке экрана. */
  open = $state<{ name: string; tracks: Track[]; playlist?: string } | null>(null)
  /** Сколько треков не вошло (больше `SET_MAX`) — шторка говорит об этом. */
  cut = $state(0)
  curve = $state<SetCurve>('wave')
  energy = $state.raw<SetEnergy | null>(null)
  editingEnergy = $state(false)
  #baselines = new Map<SetLength, { key: string; result: TimedSet }>()
  done = $state(0)
  /** Анализы по ref; null — не вышло. */
  #found = $state.raw<Map<string, BlendAnalysis | null>>(new Map())
  #seq = 0
  #owner = ''
  #revision = 0
  #profiles: Promise<Map<string, TrackSound | null>> | null = null
  minutes = $state<SetLength>(0)
  #preview = $state.raw<Preview | null>(null)
  pins = $state.raw<ReadonlySet<string>>(new Set())
  busy = $state(false)
  validating = $state(false)
  failed = $state(false)
  notice = $state('')
  excluded = $state(0)

  constructor() {
    onLibraryScopeChange(() => this.close())
    offline.onChange(() => { if (this.minutes) this.close() })
  }

  readonly total = $derived(this.open?.tracks.length ?? 0)
  readonly analyzing = $derived(!!this.open && this.done < this.total)
  readonly result = $derived(this.failed ? null : this.#preview?.result ?? null)
  readonly rows = $derived.by<SetView[]>(() => {
    const open = this.open
    if (!open || !this.result) return []
    return this.result.rows.map(({ ref: slot, ...row }) => ({ ...row, slot, track: open.tracks[Number(slot)] }))
  })
  readonly timed = $derived.by<TimedSet | null>(() => {
    const timed = this.#preview?.timed
    const open = this.open
    if (!open || this.busy || !this.result || !timed) return null
    return { ...timed, rows: timed.rows.map(row => ({ ...row, ref: open.tracks[Number(row.ref)].ref })) }
  })
  readonly canRebuild = $derived.by(() => {
    let free = 0
    for (const row of this.rows) {
      if (this.pins.has(row.slot)) free = 0
      else if (row.analyzed && ++free > 1) return true
    }
    return false
  })
  readonly shuffled = $derived(this.pins.size > 0 && player.shuffle)

  toggle(slot: string) {
    if (this.busy || this.validating || !this.rows.some(row => row.slot === slot)) return
    const pins = new Set(this.pins)
    if (pins.has(slot)) pins.delete(slot)
    else pins.add(slot)
    this.notice = ''
    this.pins = pins
  }

  rebuild() {
    if (!this.busy && this.canRebuild) this.select(this.minutes, this.curve, true)
  }

  async #admitted(tracks: Track[], playlist: string) {
    const saved = await api.playlist(playlist)
    if (saved.id !== playlist) return []
    return admittedSlots(tracks, saved.tracks ?? [])
  }

  /** Нумеруем вхождения после допуска и до первой сортировки. Анализ общий для одного ref. */
  async start(tracks: Track[], name: string, playlist?: string) {
    if (!tracks.length) return
    this.close()
    const seq = ++this.#seq
    this.#owner = importStamp()
    let admitted = tracks
    if (playlist && myQuotasOn()) {
      try {
        admitted = await this.#admitted(tracks, playlist)
      } catch {
        if (seq === this.#seq) toast.show(t('Не удалось проверить порядок плейлиста. Открой его заново.'))
        return
      }
      if (seq !== this.#seq) return
      if (!admitted.length) return toast.show(t('За лимитом этого плейлиста'))
    }
    const selected = admitted.slice(0, SET_MAX)
    this.excluded = tracks.length - admitted.length
    this.cut = admitted.length - selected.length
    this.open = { name, tracks: selected, playlist }
    this.done = 0
    const counts = new Map<string, number>()
    for (const tr of selected) counts.set(tr.ref, (counts.get(tr.ref) ?? 0) + 1)
    for (const [ref, count] of counts) {
      void blendAnalysis.request(ref, 'party').catch(() => null).then((a) => {
        if (seq !== this.#seq) return
        this.#found = new Map(this.#found).set(ref, a)
        this.done += count
        if (this.done === this.total) this.select(this.minutes)
      })
    }
  }

  adjust(points: SetEnergy) {
    if (points.some(p => !Number.isInteger(p) || p < 0 || p > 100 || p % 5)) return
    if (this.energy && points.every((p, i) => p === this.energy![i])) return
    this.select(this.minutes, this.curve, false, points)
  }

  preset(curve: SetCurve) {
    this.select(this.minutes, curve, false, null)
  }

  select(minutes: SetLength, curve = this.curve, rebuild = false, energy = this.energy) {
    if (this.validating || !this.open) return
    const revision = ++this.#revision
    this.curve = curve
    this.energy = energy
    this.minutes = minutes
    this.notice = ''
    this.failed = false
    if (this.analyzing) return
    const { tracks } = this.open
    const current = () => revision === this.#revision
    const previous = this.#preview
    const before = previous?.result.rows.map(row => row.ref) ?? []
    const input = tracks.map((tr, i) => inputOf(String(i), this.#found.get(tr.ref)))
    const pins = this.pins
    let order: string[] | undefined
    if (previous?.energy && energy && !rebuild && curve === previous.curve) {
      // Перемещение узла не даёт предыдущей ручной кривой изменить базовую длину.
      if (previous.pins === pins) order = previous.order
      else if (pins.size) order = [...before, ...input.map(row => row.ref).filter(id => !before.includes(id))]
    } else if (rebuild || pins.size) {
      const rest = input.filter(row => !before.includes(row.ref))
      const reorder = rebuild || curve !== previous?.curve || (previous?.energy && !energy)
      order = [
        ...(reorder ? gapOrder(input, before, pins, curve, rebuild && !energy) : before),
        ...buildSet(rest, curve).rows.map(row => row.ref),
      ]
    }
    const edit = energy ? { points: energy, pins, before: order ?? [], rebuild } : undefined
    const accept = (result: SetResult, timed: TimedSet | null) => {
      if (!current()) return
      this.busy = false
      if (previous && !anchorFits(before, result.rows.map(row => row.ref), this.pins)) {
        this.minutes = previous.minutes
        this.curve = previous.curve
        this.energy = previous.energy
        this.notice = t('Закреплённые места не помещаются. Оставили прежний порядок.')
        return
      }
      this.#preview = { result, timed, minutes, curve, energy, order, pins }
    }
    if (!minutes) {
      const selected = edit ? energyOrder(input, curve, edit, input.length) : order
      accept(selected ? rankInOrder(input, selected) : buildSet(input, curve), null)
      return
    }
    this.busy = true
    const profiles = this.#profiles ??= this.#loadProfiles(tracks, this.#seq)
    void profiles.then(async sounds => {
      if (!current()) return
      const playable = new Set(playableQueue(tracks, 0, offline.allows).tracks)
      const prefs = currentBlendSettings()
      const cf = Number(settings.get('audio.crossfade'))
      const rows = tracks.map((track, i) => {
        const saved = sounds.get(track.ref) ?? null
        const sound = ownSound(saved, tempo.keep, tempo.nextSound)
        // tempo.trackChanged оставляет разовую скорость только при первом запуске
        // или повторе текущей записи. Остальные берут профиль либо общую скорость.
        const first = player.current?.ref === track.ref || (!player.current && !saved && !tempo.keep)
          ? { rate: tempo.rate, linked: tempo.linked } : undefined
        return {
          ref: String(i), durationMs: track.duration_ms, rate: sound.rate, linked: sound.linked, first,
          analysis: this.#found.get(track.ref) ?? null, vocals: player.blendVocalsOf(track.ref)?.timing,
        }
      }).filter((_, i) => playable.has(tracks[i]))
      const crossfadeMs = Number.isFinite(cf) && cf > 0 ? cf * 1000 : 6000
      const key = JSON.stringify([curve, order, prefs, crossfadeMs, pairNotes.version,
        rows.map(({ ref, durationMs, rate, linked, first, vocals }) => [ref, durationMs, rate, linked, first, vocals])])
      const timed = await timeSet(rows, curve, minutes, {
        settings: prefs, current, order, crossfadeMs, energy: edit, base: { key, cache: this.#baselines },
        feedback: (a, b) => pairNotes.bind(a, b).catch(() => undefined),
      })
      accept(timed, timed)
    }).catch(() => {
      if (current()) {
        this.#profiles = null
        this.busy = false
        if (previous && (this.pins.size || energy || previous.energy)) {
          this.minutes = previous.minutes
          this.curve = previous.curve
          this.energy = previous.energy
          this.notice = t('Не удалось узнать скорость треков. Выбери длительность ещё раз.')
        } else this.failed = true
      }
    })
  }

  // Сначала читаем общий индекс. Профили нужны только у треков со своим звуком.
  async #loadProfiles(tracks: Track[], seq: number) {
    const refs = new Set(await api.trackSoundRefs())
    const own = [...new Set(tracks.map(t => t.ref))].filter(ref => refs.has(ref))
    const profiles = new Map<string, TrackSound | null>()
    for (let i = 0; i < own.length && seq === this.#seq; i += 4) {
      await Promise.all(own.slice(i, i + 4).map(async ref => profiles.set(ref, await api.trackSound(ref))))
    }
    return profiles
  }

  close() {
    this.#seq++
    this.#owner = ''
    this.#revision++
    this.minutes = 0
    this.energy = null
    this.editingEnergy = false
    this.#baselines.clear()
    this.#profiles = null
    this.#found = new Map()
    this.#preview = null
    this.pins = new Set()
    this.busy = this.validating = this.failed = false
    this.notice = ''
    // ещё не начатые анализы этого сета больше не нужны — снять из очереди (идущие доработают)
    if (this.open) blendAnalysis.cancel(this.open.tracks.map((tr) => tr.ref))
    this.open = null
  }

  /** Треки в порядке сета. */
  ordered(): Track[] {
    return this.rows.map((r) => r.track)
  }

  /** Перепроверяем именно выбранные вхождения. За время анализа могла поменяться
   * квота, позиция в своём плейлисте, владелец или сам открытый сет. */
  async #checked(play: boolean) {
    const open = this.open
    const list = this.ordered()
    if (!open || !list.length || this.busy || this.validating) return
    const seq = this.#seq
    const intent = player.intentGeneration
    this.validating = true
    try {
      if (open.playlist && myQuotasOn()) {
        const admitted = await this.#admitted(list, open.playlist).catch(() => null)
        if (seq !== this.#seq) return
        if (!admitted) {
          this.notice = t('Не удалось проверить порядок плейлиста. Открой его заново.')
          return
        }
        if (admitted.length !== list.length) {
          this.notice = t('Порядок плейлиста изменился. Собери сет заново.')
          return
        }
      }
      if (!play) {
        if (!this.#owner || this.#owner !== importStamp()) {
          this.notice = t('Аккаунт изменился. Начни перенос заново.')
          return
        }
        const saved = await saveToMine({ scopeToken: this.#owner, name: t('Сет · {name}', { name: open.name }), tracks: list })
        if (saved && seq === this.#seq) this.close()
        return
      }
      // Пока читался плейлист, пользователь мог вручную сменить очередь или поставить паузу.
      if (intent !== player.intentGeneration || remoteFlags.off('blend') || this.shuffled) return
      if (deepLocked(mySubscription())) return toast.show(deepReason())
      if (this.pins.size && playableQueue(list, 0, offline.allows).tracks.length !== list.length) {
        this.notice = t('Не все треки доступны. Собери сет заново.')
        return
      }
      settings.set('audio.blend', true)
      this.close()
      await player.playList(list, 0, null, t('Сет · {name}', { name: open.name }))
    } finally {
      if (seq === this.#seq) this.validating = false
    }
  }

  play() { return this.#checked(true) }
  save() { return this.#checked(false) }
}

export const setBuilder = new SetBuilderStore()
