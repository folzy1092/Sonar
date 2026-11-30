// «Вкус» сам из статистики (docs/TASTE_AUTO.md) поверх ядра `taste-shades.ts`: грузит сырьё из Rust (`taste_sources`)
// и связи карты исполнителей, считает оттенки и подсказки, пишет уровни в `wave.artist_prefs`. Экран — Плеер → Вкус.
import { api } from './api'
import { mapApi } from './artist-map/api'
import { artistTaste } from './artist-prefs.svelte'
import { artistKey } from './artist-prefs-core'
import {
  hideHint,
  mapEdges,
  shadeLevel,
  MIN_PLAYS,
  releaseArtistKeys,
  tasteHints,
  tasteShades,
  withShadeLevel,
  type AroundCandidate,
  type Shade,
  type ShadeLevel,
  type TasteArtist,
  type TasteEdge,
  type TasteHint,
  type TasteView,
} from './taste-shades'
import { settings } from './settings.svelte'
import { isTauri } from './tauri'

/** Сколько соседей карты у самого большого оттенка брать в «Из окружения». */
const AROUND = 12

class TasteAuto {
  artists = $state<TasteArtist[]>([])
  edges = $state<TasteEdge[]>([])
  around = $state<AroundCandidate[]>([])
  /** null — ещё не грузили; false — не вышло (вне приложения или ошибка). */
  loaded = $state<boolean | null>(null)

  /** Группы и доли зависят только от статистики; уровень оттенка — от `wave.artist_prefs`: клик по уровню не пересчитывает
   *  распространение меток. */
  private readonly base: TasteView = $derived(tasteShades(this.artists, this.edges, {}))
  readonly view: TasteView = $derived({
    ...this.base,
    shades: this.base.shades.map((s) => ({ ...s, level: shadeLevel(s.keys, artistTaste.prefs) })),
  })
  /** Меньше 10 прослушиваний за 90 дней — пустое состояние. */
  readonly empty = $derived(this.view.total < MIN_PLAYS)
  readonly hints: TasteHint[] = $derived(
    tasteHints(this.artists, artistTaste.prefs, this.around, settings.get('wave.taste_hidden') ?? {}, Date.now()),
  )

  private loading: Promise<void> | null = null

  /** Загрузить (повторный вызов, пока идёт первый, ждёт его). */
  load(): Promise<void> {
    this.loading ??= this.fetch().finally(() => (this.loading = null))
    return this.loading
  }

  private async fetch() {
    if (!isTauri) {
      this.loaded = false
      return
    }
    try {
      const src = await api.tasteSources()
      // связи карты (подписки, общие треки медиатеки, похожие) — к соавторам из прослушиваний; карта не собралась — без них
      const graph = await mapApi.graph().catch(() => null)
      const fromMap = graph ? mapEdges(src.artists, graph.edges.map((e) => ({ a: e.a, b: e.b, w: e.weight }))) : []
      this.artists = src.artists
      this.edges = [...src.edges, ...fromMap]
      this.loaded = true
      void this.loadAround()
    } catch {
      this.loaded = false
    }
  }

  /** «Из окружения {artist}»: соседи по карте у главного артиста самого большого оттенка. */
  private async loadAround() {
    const top = this.view.shades[0]
    const lead = top ? this.artists.find((a) => a.key === top.keys[0]) : undefined
    if (!lead) return
    const list = await mapApi.neighbors(lead.name, AROUND).catch(() => [])
    this.around = list.map((n) => ({ name: n.name, from: lead.name }))
  }

  /** Артисты оттенка с именами — для раскрытого списка. */
  members(shade: Shade): TasteArtist[] {
    const byKey = new Map(this.artists.map((a) => [a.key, a]))
    return shade.keys.map((k) => byKey.get(k)).filter((a): a is TasteArtist => !!a)
  }

  /** Уровень всем артистам оттенка (тихо — тост про десяток артистов не нужен). */
  setShade(shade: Shade, level: ShadeLevel) {
    settings.set('wave.artist_prefs', withShadeLevel(artistTaste.prefs, this.members(shade), level))
    // «Нет» — их нет совсем: уже поставленные волной треки уходят из «Далее», как у «Никогда» в меню трека
    if (level === 'never') artistTaste.dropArtists(shade.keys)
  }

  /** Уровень одному артисту из раскрытого оттенка («Средне» — снять). */
  setArtist(name: string, level: ShadeLevel) {
    settings.set('wave.artist_prefs', withShadeLevel(artistTaste.prefs, [{ name }], level))
    if (level === 'never') artistTaste.dropArtists([artistKey(name)])
  }

  /** Ответ на подсказку — одна кнопка; подсказка уходит (уровень выставлен) и больше не вернётся сама. */
  answer(h: TasteHint) {
    artistTaste.set(h.name, h.level, true)
    this.dismiss(h)
  }

  dismiss(h: TasteHint) {
    settings.set('wave.taste_hidden', hideHint(settings.get('wave.taste_hidden') ?? {}, h.id, Date.now()))
  }

  /** Чьи новинки звать (TASTE_AUTO §2.5) — для `release_feed`; оттенки не собрались — null (лента как раньше). */
  async releaseFilter(): Promise<{ allow: string[]; block: string[] } | null> {
    // каждый раз заново: Sonar неделями живёт в трее, а оттенки меняются (запрос локальный, повторы склеиваются)
    await this.load()
    // истории почти нет (перенос из Dotify, долгий перерыв) — лента как раньше: подписки и самые слушаемые
    if (this.loaded !== true || this.empty) return null
    const prefs = artistTaste.prefs
    const block = Object.entries(prefs)
      .filter(([, p]) => p?.level === 'less' || p?.level === 'never')
      .map(([k]) => k)
    // подписки Rust добавит сам (сохранённые исполнители), здесь — оттенки ≥ 2 % и «Чаще»
    return { allow: [...releaseArtistKeys(this.view, prefs, [])], block }
  }
}

export const tasteAuto = new TasteAuto()
