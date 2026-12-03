// «Прогулка» по карте исполнителей (ПК): Sonar Mix идёт от выбранного исполнителя по соседям —
// несколько треков с каждой остановки, следующая остановка подгружается, когда очередь подходит к концу.
// Правила хода — `lib/artist-map/walk.ts`; камера карты идёт за треком через `stopOf` (`ArtistMap.svelte`).
// Треки остановки: исполнитель из медиатеки — свои треки (`artist_cluster_tracks`), снаружи — топ со
// страницы исполнителя в сервисе.
import { untrack } from 'svelte'
import { api, rawError, type Track } from '../lib/api'
import { mapApi, type MapGraph, type MapNode } from '../lib/artist-map/api'
import { artistRef } from '../lib/artist-map/graph'
import { WALK_PER_STOP, nextStop, pickStopTracks } from '../lib/artist-map/walk'
import { t } from '../lib/i18n.svelte'
import { isTauri } from '../lib/tauri'
import { artistTaste } from '../lib/artist-prefs.svelte'
import { wave } from './my-wave.svelte'
import { player } from './player.svelte'

export const WALK_CONTEXT = 'artist-walk'
/** Как у волны и «Авто похожих»: 👎 и артисты «Никогда» в прогулку не попадают. */
const skipTrack = (tr: Track) => wave.isDisliked(tr.ref) || artistTaste.isNever(tr)
/** Подгружать следующую остановку, когда до конца очереди осталось столько треков. */
const PREFETCH_LEFT = 2
/** Сколько остановок подряд пробовать, если у соседа не нашлось треков. */
const HOP_TRIES = 4
/** Сколько треков просить у медиатеки, чтобы после отсева сыгранных осталось на остановку. */
const LOCAL_ASK = WALK_PER_STOP * 4

class ArtistWalk {
  /** Исполнитель, от которого пошли (ключ карты). */
  from = $state<string | null>(null)
  loading = $state(false)

  active = $derived(player.context === WALK_CONTEXT)

  private graph: MapGraph | null = null
  private byKey = new Map<string, MapNode>()
  private trail: string[] = []
  private visited = new Set<string>()
  private served = new Set<string>()
  /** ref трека → ключ остановки: камера карты летит к исполнителю играющего трека. */
  private stops = new Map<string, string>()
  private epoch = 0
  private run: Promise<void> | null = null
  private ended = false
  private watching = false

  /** Остановка, с которой играет трек (`null` — трек не из прогулки). */
  stopOf(ref: string | undefined): string | null {
    return ref ? (this.stops.get(ref) ?? null) : null
  }

  /** Начать прогулку от исполнителя. false — ни у него, ни у соседей треков не нашлось. */
  async start(graph: MapGraph, key: string): Promise<boolean> {
    const node = graph.nodes.find((n) => n.key === key)
    if (!node) return false
    this.watch()
    const epoch = ++this.epoch
    this.graph = graph
    this.byKey = new Map(graph.nodes.map((n) => [n.key, n]))
    this.trail = [key]
    this.visited = new Set([key])
    this.served = new Set()
    this.stops = new Map()
    this.ended = false
    this.run = null
    this.from = key
    this.loading = true
    try {
      let first = await this.load(node)
      // у самого исполнителя пусто — сразу к соседям
      if (!first.length) first = await this.hop(epoch)
      if (epoch !== this.epoch || !first.length) return false
      await player.playList(first, 0, WALK_CONTEXT, t('Sonar Mix · прогулка от {name}', { name: node.name }))
      return true
    } finally {
      if (epoch === this.epoch) this.loading = false
    }
  }

  /** Догрузка: следящий эффект создаётся один раз, при первой прогулке. */
  private watch() {
    if (this.watching) return
    this.watching = true
    $effect.root(() => {
      $effect(() => {
        if (player.context !== WALK_CONTEXT) return
        const left = player.order.length - 1 - player.pos
        if (left < PREFETCH_LEFT) untrack(() => void this.more())
      })
    })
  }

  private more(): Promise<void> {
    if (this.run || this.ended || !this.graph) return this.run ?? Promise.resolve()
    const epoch = this.epoch
    const run = (async () => {
      const tracks = await this.hop(epoch)
      if (epoch !== this.epoch || player.context !== WALK_CONTEXT) return
      if (tracks.length) await player.addToQueue(tracks, false)
    })().finally(() => {
      if (this.run === run) this.run = null
    })
    this.run = run
    return run
  }

  /** Следующие остановки, пока у какой-нибудь не найдутся треки. */
  private async hop(epoch: number): Promise<Track[]> {
    for (let i = 0; i < HOP_TRIES; i++) {
      const key = this.graph ? nextStop(this.graph, this.trail, this.visited) : null
      const node = key ? this.byKey.get(key) : undefined
      if (!key || !node) {
        this.ended = true
        return []
      }
      this.visited.add(key)
      this.trail.push(key)
      const tracks = await this.load(node)
      if (epoch !== this.epoch) return []
      if (tracks.length) return tracks
    }
    return []
  }

  private async load(node: MapNode): Promise<Track[]> {
    let raw: Track[] = []
    try {
      if (node.discovered) raw = await mapApi.clusterTracks([node.name], LOCAL_ASK)
      const ref = artistRef(node)
      if (pickStopTracks(raw, this.served, skipTrack).length === 0 && ref) raw = (await api.artistPage(ref)).top
    } catch (e) {
      if (isTauri) void api.logFrontend('warn', `прогулка по карте: «${node.name}»: ${rawError(e)}`).catch(() => {})
    }
    const picked = pickStopTracks(raw, this.served, skipTrack)
    for (const tr of picked) {
      this.served.add(tr.ref)
      this.stops.set(tr.ref, node.key)
    }
    return picked
  }
}

export const artistWalk = new ArtistWalk()
