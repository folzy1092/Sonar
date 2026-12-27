// Шторка сет-билдера (docs/PACK_2.md §1): открывается из панели выбора треков и меню плейлиста. Сначала
// досчитывает анализ сведения тем трекам, у кого его нет («Анализирую 7 из 23»), потом строит порядок
// (`set-builder.ts`) под выбранную кривую энергии. «Играть со сведением» — очередь в порядке сета и включённое
// Сведение, ⊕ «В мои плейлисты» — свой плейлист «Сет · <имя> (копия)» (COMMUNITY Э10).

import { setSource, sameSource, versionPoints, writeVersion, type SetVersion } from './set-versions'
import { playlistRow } from '../playlist-queue'
import { api, type ListTrack, type SetFile, type Track, type TrackSound } from '../../lib/api'
import { onLibraryScopeChange } from '../../lib/library-scope'
import { isMissingLocal, playableQueue } from '../../lib/local'
import { offline } from '../../lib/offline.svelte'
import { tempo } from '../tempo.svelte'
import { currentBlendSettings, ownSound } from './player-host'
import { pairNotes } from './pair-notes.svelte'
import { BUILT_SET } from './set-map.svelte'
import { admittedSlots, anchorFits, energyOrder, gapOrder, rankInOrder } from './set-builder-slots'
import { fileReport, hiddenFiles, matches, replacement, type Replacement, type SetReport } from './set-builder-offline'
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
  timingKey?: string
  minutes: SetLength
  curve: SetCurve
  energy: SetEnergy | null
  order?: string[]
  pins: ReadonlySet<string>
}

const inputOf = (ref: string, sourceRef: string, a?: BlendAnalysis | null): SetInput => ({
  ref, sourceRef, bpm: a?.bpm ?? null, key: a?.key ?? null, loudness: a?.loudness ?? null,
})

class SetBuilderStore {
  /** Открытая шторка: имя источника (плейлист, «Выбранное») и треки в порядке экрана. */
  open = $state<{ name: string; tracks: Track[]; playlist?: string; source: string } | null>(null)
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
  checking = $state(false)
  report = $state.raw<SetReport | null>(null)
  swap = $state.raw<Replacement | null>(null)
  #probe = 0
  #monitor = false
  #original = new Set<string>()

  constructor() {
    onLibraryScopeChange(() => this.close())
    offline.onChange(on => {
      if (!this.open) return
      this.#resetReport()
      if (on && !this.validating) void this.checkFiles()
    })
  }

  readonly total = $derived(this.open?.tracks.length ?? 0)
  readonly analyzing = $derived(!!this.open && this.done < this.total)
  readonly result = $derived(this.failed ? null : this.#preview?.result ?? null)
  readonly rows = $derived.by<SetView[]>(() => {
    const open = this.open
    if (!open || !this.result) return []
    return this.result.rows.map(({ ref: slot, ...row }) => ({ ...row, slot, track: this.swap?.slot === slot ? this.swap.track : open.tracks[Number(slot)] }))
  })
  readonly timed = $derived.by<TimedSet | null>(() => {
    const timed = this.#preview?.timed
    const open = this.open
    if (!open || this.busy || !this.result || !timed) return null
    return { ...timed, rows: timed.rows.map(row => ({ ...row, ref: this.swap?.slot === row.ref ? this.swap.track.ref : open.tracks[Number(row.ref)].ref })) }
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
    this.#resetReport()
    if (offline.on || this.#monitor) void this.checkFiles()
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
  async start(tracks: Track[], name: string, playlist?: string, source = playlist ? 'playlist:' + playlist : 'selection') {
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
    // В резерв не должен попасть трек за сотой позицией или за квотой.
    // На анализ по-прежнему отправляем только рабочий набор.
    this.#original = new Set(tracks.map(t => t.ref))
    const selected = admitted.slice(0, SET_MAX)
    this.excluded = tracks.length - admitted.length
    this.cut = admitted.length - selected.length
    this.open = { name, tracks: selected, playlist, source }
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

  #resetReport() {
    this.#probe++
    this.report = null
    this.checking = false
  }

  #report(rows: readonly SetView[], files: readonly (SetFile | null)[]) {
    const swap = this.swap
    const verified = swap ? files.map((file, i) =>
      rows[i]?.slot === swap.slot && !matches(swap, file) ? null : file) : files
    return fileReport(rows, verified, this.#found)
  }

  async checkFiles(explicit = false) {
    const open = this.open
    const rows = this.rows
    if (!open || !rows.length || this.validating || this.busy || this.analyzing) return
    if (explicit) this.#monitor = true
    const probe = ++this.#probe
    const stamp = this.#owner
    const current = () => probe === this.#probe && stamp === importStamp()
    this.checking = true
    this.report = null
    if (explicit) this.notice = ''
    try {
      if (!stamp || !current()) throw new Error('session')
      const files = await api.offlineSetFiles(rows.map(r => r.track.ref), stamp)
      if (!current()) return
      const report = this.#report(rows, files)
      const missing = report.missing[0]
      if (report.missing.length === 1 && !this.swap && !this.pins.has(missing.slot)) {
        report.offer = await replacement(missing, open.tracks, this.#original, stamp, current)
      }
      if (current()) this.report = report
    } catch {
      if (probe === this.#probe) this.notice = t('Проверь файлы ещё раз.')
    } finally {
      if (probe === this.#probe) this.checking = false
    }
  }

  async changeFile(undo = false) {
    const change = undo ? this.swap : this.report?.offer
    if (!change || !this.open || this.busy || this.validating || this.checking || this.analyzing) return
    if (this.pins.has(change.slot)) {
      this.notice = t('Сначала открепи этот трек.')
      return
    }
    if (!undo) {
      const probe = ++this.#probe
      this.checking = true
      try {
        const refs = [...this.open.tracks.map(t => t.ref), change.track.ref]
        const hidden = await hiddenFiles(this.#original, this.open.tracks, this.#owner, () => probe === this.#probe)
        if (probe !== this.#probe) return
        const files = await api.offlineSetFiles(refs, this.#owner)
        if (probe !== this.#probe) return
        const target = files.at(-1)
        // Файлы идут в исходном порядке. Проверяем только места, вошедшие в сет выбранной длины.
        const rows = this.rows
        const { missing } = this.#report(rows, rows.map(row => files[Number(row.slot)]))
        if (this.#owner !== importStamp() || files.length !== refs.length || !target || !matches(change, target) || hidden.has(target.identity) ||
            missing.length !== 1 || missing[0].slot !== change.slot || files.slice(0, -1).some(f => f?.file === target.file)) {
          throw new Error('changed')
        }
      } catch {
        if (probe === this.#probe) {
          this.notice = t('Проверь файлы ещё раз.')
          this.report = null
        }
        return
      } finally {
        if (probe === this.#probe) this.checking = false
      }
    }
    this.select(this.minutes, this.curve, false, this.energy, undo ? null : change)
  }

  select(minutes: SetLength, curve = this.curve, rebuild = false, energy = this.energy, swap = this.swap) {
    if (this.validating || !this.open) return
    this.#resetReport()
    const changing = swap !== this.swap
    const revision = ++this.#revision
    this.curve = curve
    this.energy = energy
    this.minutes = minutes
    this.notice = ''
    this.failed = false
    if (this.analyzing) return
    const tracks = this.open.tracks.map((track, i) => swap?.slot === String(i) ? swap.track : track)
    const analysis = (ref: string) => swap?.track.ref === ref ? swap.analysis : this.#found.get(ref)
    const current = () => revision === this.#revision
    const previous = this.#preview
    const before = previous?.result.rows.map(row => row.ref) ?? []
    const input = tracks.map((tr, i) => inputOf(String(i), tr.ref, analysis(tr.ref)))
    const pins = this.pins
    let order: string[] | undefined
    if (changing) {
      // Примеряем одну замену на прежних местах. Автоподбор не может выкинуть соседа.
      order = before
    } else if (previous?.energy && energy && !rebuild && curve === previous.curve) {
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
    const edit = energy && !changing ? { points: energy, pins, before: order ?? [], rebuild } : undefined
    const accept = (result: SetResult, timed: TimedSet | null, timingKey?: string) => {
      if (!current()) return
      this.busy = false
      if (changing && (result.rows.length !== before.length || result.rows.some((row, i) => row.ref !== before[i]))) {
        this.notice = t('Замена не помещается в сет. Выбери другую длину.')
        if (offline.on || this.#monitor) void this.checkFiles()
        return
      }
      if (previous && !anchorFits(before, result.rows.map(row => row.ref), this.pins)) {
        this.minutes = previous.minutes
        this.curve = previous.curve
        this.energy = previous.energy
        this.notice = t('Закреплённые места не помещаются. Оставили прежний порядок.')
        if (offline.on || this.#monitor) void this.checkFiles()
        return
      }
      if (changing) {
        if (this.swap) this.#found.delete(this.swap.track.ref)
        this.swap = swap
        if (swap) this.#found.set(swap.track.ref, swap.analysis)
        this.#profiles = null
        this.#baselines.clear()
      }
      this.#preview = { result, timed, timingKey, minutes, curve, energy, order: changing ? undefined : order, pins: changing ? new Set<string>() : pins }
      if (offline.on || this.#monitor) void this.checkFiles()
    }
    if (!minutes) {
      const selected = edit ? energyOrder(input, curve, edit, input.length) : order
      accept(selected ? rankInOrder(input, selected) : buildSet(input, curve), null)
      return
    }
    this.busy = true
    const profiles = changing ? this.#loadProfiles(tracks, this.#seq)
      : this.#profiles ??= this.#loadProfiles(tracks, this.#seq)
    void profiles.then(async sounds => {
      if (!current()) return
      const { rows, prefs, crossfadeMs, timingKey } = this.#inputs(tracks, sounds, analysis)
      const key = JSON.stringify([curve, order, timingKey])
      const timed = await timeSet(rows, curve, minutes, {
        settings: prefs, current, order, frozen: changing, crossfadeMs, energy: edit, base: changing ? undefined : { key, cache: this.#baselines },
        feedback: (a, b) => pairNotes.bind(a, b).catch(() => undefined),
      })
      accept(timed, timed, timingKey)
    }).catch(() => {
      if (current()) {
        this.#profiles = null
        this.busy = false
        if (previous && (changing || this.pins.size || energy || previous.energy)) {
          this.minutes = previous.minutes
          this.curve = previous.curve
          this.energy = previous.energy
          this.notice = t('Не удалось узнать скорость треков. Выбери длительность ещё раз.')
          if (offline.on || this.#monitor) void this.checkFiles()
        } else this.failed = true
      }
    })
  }

  #inputs(tracks: Track[], sounds: Map<string, TrackSound | null>, analysis: (ref: string) => BlendAnalysis | null | undefined) {
    const prefs = currentBlendSettings()
    const cf = Number(settings.get('audio.crossfade'))
    const crossfadeMs = Number.isFinite(cf) && cf > 0 ? cf * 1000 : 6000
    const rows = this.#timingRows(tracks, sounds, analysis)
    const timingKey = JSON.stringify([prefs, crossfadeMs, pairNotes.version,
      rows.map(({ ref, durationMs, rate, linked, first, vocals }) =>
        [ref, durationMs, rate, linked, first?.rate ?? rate, first?.linked ?? linked, vocals])])
    return { rows, prefs, crossfadeMs, timingKey }
  }

  #timingRows(tracks: Track[], sounds: Map<string, TrackSound | null>, analysis: (ref: string) => BlendAnalysis | null | undefined) {
    return tracks.map((track, i) => {
      const saved = sounds.get(track.ref) ?? null
      const sound = ownSound(saved, tempo.keep, tempo.nextSound)
      // tempo.trackChanged оставляет разовую скорость только при первом запуске
      // или повторе текущей записи. Остальные берут профиль либо общую скорость.
      const first = player.current?.ref === track.ref || (!player.current && !saved && !tempo.keep)
        ? { rate: tempo.rate, linked: tempo.linked } : undefined
      return {
        ref: String(i), sourceRef: track.ref, durationMs: track.duration_ms, rate: sound.rate, linked: sound.linked, first,
        analysis: analysis(track.ref) ?? null, vocals: player.blendVocalsOf(track.ref)?.timing,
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
    this.#resetReport()
    this.#monitor = false
    this.#original.clear()
    this.swap = null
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

  async version(key: string, restore?: SetVersion) {
    const open = this.open, preview = this.#preview
    if (!open || !preview || !this.result?.rows.length || this.busy || this.validating || this.checking || this.analyzing) return
    this.validating = true
    const seq = this.#seq, revision = ++this.#revision
    const current = () => seq === this.#seq && revision === this.#revision && this.#owner === importStamp()
    try {
      if (!this.#owner || !current()) throw new Error('session')
      const tracks = open.tracks
      let swap: Replacement | null = null
      if (restore) {
        if (!sameSource(restore, tracks)) return 'changed'
        if (restore.replacement) {
          const r = restore.replacement
          swap = await replacement({ slot: String(r.slot), track: tracks[r.slot] },
            tracks, this.#original, this.#owner, current, r) ?? null
          if (!current()) return
          if (!swap) return 'changed'
        }
      }
      const order = this.rows.map(r => Number(r.slot))
      const effective = tracks.map((t, i) => this.swap?.slot === String(i) ? this.swap.track : t)
      let forecast = preview.timed
      if (!forecast) {
        const sounds = await (this.#profiles ??= this.#loadProfiles(effective, seq))
        if (!current()) return
        const rows = this.#timingRows(effective, sounds, ref => this.#found.get(ref))
        const cf = Number(settings.get('audio.crossfade'))
        forecast = await timeSet(rows, this.curve, 0, {
          settings: currentBlendSettings(), current, order: order.map(String), frozen: true,
          crossfadeMs: Number.isFinite(cf) && cf > 0 ? cf * 1000 : 6000,
          feedback: (a, b) => pairNotes.bind(a, b).catch(() => undefined),
        })
      }
      if (!current()) return
      const s = this.swap
      const versions = writeVersion(key, {
        v: 1, id: crypto.randomUUID(), createdMs: Date.now(), undo: !!restore,
        source: setSource(tracks), order, pins: [...this.pins].map(Number),
        baseOrder: preview.order?.map(Number), basePins: [...preview.pins].map(Number),
        curve: this.curve, minutes: this.minutes, energy: this.energy,
        replacement: s ? { slot: Number(s.slot), ref: s.track.ref, durationMs: s.track.duration_ms,
          bytes: s.checked.bytes, stamp: s.checked.stamp } : undefined,
        estimateMs: forecast.rows.length === order.length ? forecast.durationMs : undefined,
        transitions: versionPoints(order, forecast),
      })
      if (!restore) return versions
      // Сначала сохраняем черновик. Ни ошибка записи, ни поздний ответ не меняют редактор.
      this.#resetReport()
      this.#profiles = null
      this.#baselines.clear()
      if (this.swap) this.#found.delete(this.swap.track.ref)
      if (swap) this.#found.set(swap.track.ref, swap.analysis)
      this.swap = swap
      this.curve = restore.curve
      this.energy = restore.energy
      this.editingEnergy = !!restore.energy
      this.minutes = restore.minutes
      this.pins = new Set(restore.pins.map(String))
      const pins = restore.basePins.length === this.pins.size && restore.basePins.every(i => this.pins.has(String(i)))
        ? this.pins : new Set(restore.basePins.map(String))
      const input = tracks.map((t, i) => inputOf(String(i), t.ref, this.#found.get(swap?.slot === String(i) ? swap.track.ref : t.ref)))
      const result = rankInOrder(input, restore.order.map(String))
      this.#preview = { result, timed: null, minutes: this.minutes, curve: this.curve, energy: this.energy,
        pins, order: restore.baseOrder?.map(String) }
      this.notice = t('Версия восстановлена')
      return versions
    } catch {
      if (current()) this.#profiles = null
      return
    } finally {
      if (seq === this.#seq) {
        this.validating = false
        if ((offline.on || this.#monitor) && !this.report) void this.checkFiles()
      }
    }
  }

  /** Треки в порядке сета. */
  ordered(): Track[] {
    return this.rows.map((r) => r.track)
  }

  /** Перепроверяем именно выбранные вхождения. За время анализа могла поменяться
   * квота, позиция в своём плейлисте, владелец или сам открытый сет. */
  async #checked(play: boolean) {
    const open = this.open
    let list = this.ordered()
    if (!open || !list.length || this.busy || this.validating || this.checking) return
    const seq = this.#seq
    const intent = player.intentGeneration
    this.validating = true
    try {
      // При смене длины можно повторно использовать профиль. При запуске нужен
      // свежий снимок: скорость могла поменяться даже без закрытия шторки.
      const timingKey = play && this.#preview?.timingKey
      const effective = open.tracks.map((t, i) => this.swap?.slot === String(i) ? this.swap.track : t)
      let sounds: Map<string, TrackSound | null> | undefined
      if (timingKey) {
        try {
          sounds = await this.#loadProfiles(effective, seq)
        } catch {
          if (seq === this.#seq) {
            this.#profiles = null
            this.notice = t('Не удалось узнать скорость треков. Выбери длительность ещё раз.')
          }
          return
        }
        if (seq !== this.#seq || intent !== player.intentGeneration) return
      }
      if (open.playlist && myQuotasOn()) {
        // Допуск проверяется у исходных вхождений, в том числе у заменённого.
        const source = this.rows.map(row => open.tracks[Number(row.slot)])
        const admitted = await this.#admitted(source, open.playlist).catch(() => null)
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
      if (offline.on || this.swap || this.report) {
        const files = await api.offlineSetFiles(list.map(t => t.ref), this.#owner).catch(() => null)
        if (seq !== this.#seq) return
        if (!files || files.length !== list.length || this.#owner !== importStamp()) {
          this.notice = t('Проверь файлы ещё раз.')
          this.report = null
          return
        }
        const checked = this.#report(this.rows, files)
        // Подключённый заново диск: карточка в открытом плейлисте ещё может быть серой.
        // Меняем только снимок для этой очереди и только после проверки текущего файла.
        list = list.map((track, i) => isMissingLocal(track) && files[i] ? { ...track, available: true } : track)
        const staleSwap = this.swap && checked.missing.some(row => row.slot === this.swap?.slot)
        if (staleSwap || (offline.on && checked.missing.length)) {
          this.report = checked
          this.notice = t('Проверь файлы ещё раз.')
          return
        }
      }
      // Пока читался плейлист, пользователь мог вручную сменить очередь или поставить паузу.
      if (intent !== player.intentGeneration || remoteFlags.off('blend') || this.shuffled) return
      if (deepLocked(mySubscription())) return toast.show(deepReason())
      if ((offline.on || this.swap || this.pins.size) && playableQueue(list, 0, offline.allows).tracks.length !== list.length) {
        this.notice = t('Не все треки доступны. Собери сет заново.')
        return
      }
      if (sounds && this.#owner !== importStamp()) {
        this.notice = t('Аккаунт изменился. Начни перенос заново.')
        return
      }
      if (sounds && timingKey !== this.#inputs(effective, sounds, ref => this.#found.get(ref)).timingKey) {
        // Не меняем очередь, повтор и сведение. Пересчёт подчиняется тем же
        // правилам закреплений, что ручная смена цели.
        this.#profiles = Promise.resolve(sounds)
        this.#baselines.clear()
        this.validating = false
        this.select(this.minutes)
        this.notice = t('Скорость или переходы изменились. Проверь длительность ещё раз.')
        return
      }
      if (open.playlist) {
        const slots = this.rows
        list = list.map((row, i) => {
          const source = open.tracks[Number(slots[i].slot)] as Partial<ListTrack>
          return playlistRow(row, open.playlist, source.item_id, source.ref)
        })
      }
      settings.set('audio.blend', true)
      this.close()
      await player.playList(list, 0, BUILT_SET, t('Сет · {name}', { name: open.name }))
    } finally {
      if (seq === this.#seq) this.validating = false
    }
  }

  play() { return this.#checked(true) }
  save() { return this.#checked(false) }
}

export const setBuilder = new SetBuilderStore()
