// Шторка сет-билдера (docs/PACK_2.md §1): открывается из панели выбора треков и меню плейлиста. Сначала
// досчитывает анализ сведения тем трекам, у кого его нет («Анализирую 7 из 23»), потом строит порядок
// (`set-builder.ts`) под выбранную кривую энергии. «Играть со сведением» — очередь в порядке сета и включённое
// Сведение, ⊕ «В мои плейлисты» — свой плейлист «Сет · <имя> (копия)» (COMMUNITY Э10).

import type { Track } from '../../lib/api'
import { t } from '../../lib/i18n.svelte'
import { saveToMine } from '../../lib/save-mine.svelte'
import { remoteFlags } from '../../lib/remote-flags.svelte'
import { deepReason, mySubscription } from '../../lib/my-subscription.svelte'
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
  track: Track
  bpm: number | null
  key: number | null
  analyzed: boolean
  jump: boolean
}

/** Больше стольких треков сет не собирает: анализ качает каждый трек (Любимые на 2000 — часы трафика). */
export const SET_MAX = 100

const inputOf = (track: Track, a: BlendAnalysis | null): SetInput =>
  a ? { ref: track.ref, bpm: a.bpm, key: a.key, loudness: a.loudness } : { ref: track.ref, bpm: null, key: null, loudness: null }

class SetBuilderStore {
  /** Открытая шторка: имя источника (плейлист, «Выбранное») и треки в порядке экрана. */
  open = $state<{ name: string; tracks: Track[] } | null>(null)
  /** Сколько треков не вошло (больше `SET_MAX`) — шторка говорит об этом. */
  cut = $state(0)
  curve = $state<SetCurve>('wave')
  done = $state(0)
  /** Анализы по ref; null — не вышло. */
  #found = $state.raw<Map<string, BlendAnalysis | null>>(new Map())
  #seq = 0

  readonly total = $derived(this.open?.tracks.length ?? 0)
  readonly analyzing = $derived(!!this.open && this.done < this.total)
  readonly result = $derived.by<SetResult | null>(() => {
    if (!this.open || this.analyzing) return null
    const found = this.#found
    return buildSet(
      this.open.tracks.map((tr) => inputOf(tr, found.get(tr.ref) ?? null)),
      this.curve,
    )
  })
  readonly rows = $derived.by<SetView[]>(() => {
    const r = this.result
    const open = this.open
    if (!r || !open) return []
    const byRef = new Map(open.tracks.map((tr) => [tr.ref, tr]))
    return r.rows.flatMap((row) => {
      const track = byRef.get(row.ref)
      return track ? [{ track, bpm: row.bpm, key: row.key, analyzed: row.analyzed, jump: row.jump }] : []
    })
  })

  /** Открыть по трекам; один трек ref — один раз. Анализ идёт за играющим и следующим (они важнее). */
  start(tracks: Track[], name: string) {
    const all = [...new Map(tracks.map((tr) => [tr.ref, tr])).values()]
    if (!all.length) return
    this.close()
    const unique = all.slice(0, SET_MAX)
    this.cut = all.length - unique.length
    const seq = ++this.#seq
    this.open = { name, tracks: unique }
    this.done = 0
    this.#found = new Map()
    for (const tr of unique) {
      void blendAnalysis.request(tr.ref, 'party').then((a) => {
        if (seq !== this.#seq) return
        this.#found = new Map(this.#found).set(tr.ref, a)
        this.done++
      })
    }
  }

  close() {
    this.#seq++
    // ещё не начатые анализы этого сета больше не нужны — снять из очереди (идущие доработают)
    if (this.open) blendAnalysis.cancel(this.open.tracks.map((tr) => tr.ref))
    this.open = null
  }

  /** Треки в порядке сета. */
  ordered(): Track[] {
    return this.rows.map((r) => r.track)
  }

  async play() {
    const open = this.open
    const list = this.ordered()
    if (!open || !list.length) return
    // отключено дистанционно (lib/remote-flags.svelte.ts): настройку не пишем и сет не запускаем
    if (remoteFlags.off('blend')) return
    if (deepLocked(mySubscription())) return toast.show(deepReason()) // сет — сведение, Sonar Deep: настройку не пишем
    // Сведение — то же, что кнопка у плеера (Sonar Deep): включаем, выключить можно там же
    settings.set('audio.blend', true)
    this.close()
    await player.playList(list, 0, null, t('Сет · {name}', { name: open.name }))
  }

  async save() {
    const open = this.open
    const list = this.ordered()
    if (!open || !list.length) return
    this.close()
    await saveToMine({ name: t('Сет · {name}', { name: open.name }), tracks: list })
  }
}

export const setBuilder = new SetBuilderStore()
