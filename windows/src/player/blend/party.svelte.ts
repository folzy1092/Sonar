// В сете выбираем следующего из ещё не сыгранных мест реальной очереди.
// Номер вхождения сохраняется при переносе, удалённое место не создаётся заново.
import { untrack } from 'svelte'
import { onLibraryScopeChange } from '../../lib/library-scope'
import { deepLocked } from '../../lib/subscription'
import { mySubscription } from '../../lib/my-subscription.svelte'
import { remoteFlags } from '../../lib/remote-flags.svelte'
import { isRoomContext } from '../../lib/rooms/room-context'
import { t } from '../../lib/i18n.svelte'
import { offline } from '../../lib/offline.svelte'
import { player } from '../player.svelte'
import { tempo } from '../tempo.svelte'
import type { BlendAnalysis } from './analysis'
import { blendAnalysis } from './analyze.svelte'
import { PartyOrder, isPartyContext, partyBase, partyContext, trackEnergy, type PartyLook } from './party-core'
import { plan } from './planner'
import { currentBlendSettings } from './player-host'

/** Менять уже поставленный следующий, только если до конца текущего больше: потом грузится поток. */
const SWAP_GUARD_MS = 40_000
/** Оценка перехода, когда текущий трек ещё не посчитан. */
const UNKNOWN_SCORE = 0.5

class PartyStore {
  active = $state.raw<{ base: string | null; title: string | null; anchor: number } | null>(null)
  #order: PartyOrder | null = null
  // У двух одинаковых записей разные id и одна карта.
  #refs = new Map<string, string>()
  #played = new Set<string>()
  #queued: { current: number; next: number } | null = null
  #elapsedMs = 0
  #scores = new Map<string, number>()
  #scoresFor = ''
  #started = false

  get eligible() {
    return !!player.current && !player.sharedSessionProtected && !player.shuffle && player.repeat !== 'one' &&
      !remoteFlags.off('blend') && !deepLocked(mySubscription()) && player.entryIds.length === player.tracks.length &&
      player.order.some((i, p) => p > player.pos && !player.manualIndices.has(i) && !player.autoIndices.has(i) &&
        player.tracks[i]?.available !== false && offline.allows(player.tracks[i]))
  }

  /** Сет начинается на текущей деке. Не перезапускаем звук и не меняем историю. */
  start() {
    if (this.active || !this.eligible) return
    const anchor = player.entryIds[player.order[player.pos]]
    const ids: string[] = []
    for (const index of player.order.slice(player.pos)) {
      const track = player.tracks[index]
      const id = String(player.entryIds[index])
      if (ids.length && (player.manualIndices.has(index) || player.autoIndices.has(index) ||
          track.available === false || !offline.allows(track))) continue
      this.#refs.set(id, track.ref)
      ids.push(id)
    }
    player.setMap.reset()
    this.#order = new PartyOrder(ids, Math.random, String(anchor))
    this.active = { base: player.context, title: player.contextTitle, anchor }
    player.context = partyContext(player.context ?? 'queue')
    player.contextTitle = t('Сет: {name}', { name: this.active.title || t('Очередь') })
    this.#warm(this.#order.pool)
    player.saveNow()
  }

  /** Все оставшиеся места видны, включая явные повторы. */
  end() {
    const active = this.active
    if (!active || isRoomContext(player.context)) return
    this.#reset()
    if (player.context === partyContext(active.base ?? 'queue')) {
      player.setMap.finish()
      player.context = active.base
      player.contextTitle = active.title
      player.saveNow()
    }
  }

  init() {
    if (this.#started) return
    this.#started = true
    onLibraryScopeChange(() => this.#reset())
    player.onPlayedDuration((listenedMs) => {
      if (this.active && isPartyContext(player.context)) this.#elapsedMs += listenedMs
    })
    $effect.root(() => {
      $effect(() => {
        const ctx = player.context
        const active = this.active
        if (isRoomContext(ctx)) return
        if (!active) {
          // Восстановлена обычная очередь после перезапуска приложения.
          if (isPartyContext(ctx)) player.context = partyBase(ctx)
          return
        }
        if (ctx !== partyContext(active.base ?? 'queue') || !player.entryIds.includes(active.anchor)) {
          untrack(() => this.#reset())
          return
        }
        if (player.shuffle || player.repeat === 'one' || !player.blendOn) {
          untrack(() => this.end())
          return
        }
        // Изменения порядка, ручных меток и карт, в том числе при одинаковом ref.
        void player.upNext
        void player.manualIndices
        void player.autoIndices
        void player.transitioning
        void player.blend.phase
        void offline.on
        if (player.current) blendAnalysis.state(player.current.ref)
        untrack(() => this.#step())
      })
    })
  }

  #warm(ids: readonly string[]) {
    const refs = new Set(ids.map(id => this.#refs.get(id)!))
    const order = this.#order
    if (order && refs.size) void blendAnalysis.party([...refs], ref =>
      this.#order === order && order.pool.some(id => this.#refs.get(id) === ref)).catch(() => {})
  }

  #step() {
    const order = this.#order
    const cur = player.current
    if (!order || !cur) return
    const current = player.entryIds[player.order[player.pos]]
    const id = String(current)
    if (!this.#played.has(id)) {
      this.#played.add(id)
      const a = blendAnalysis.peek(cur.ref)
      order.commit(id, a ? trackEnergy(a) : null, this.#elapsedMs)
    }
    const indices = new Map<string, number>()
    for (let k = player.pos + 1; k < player.order.length; k++) {
      const i = player.order[k]
      if (player.manualIndices.has(i) || player.autoIndices.has(i)) continue
      const track = player.tracks[i]
      if (track.available !== false && offline.allows(track)) indices.set(String(player.entryIds[i]), k)
    }
    order.retain(new Set(indices.keys()))
    this.#warm(order.refill(key => blendAnalysis.state(this.#refs.get(key)!) === 'failed'))
    const at = player.pos + 1
    const head = player.order[at]
    if (head === undefined || player.manualIndices.has(head) || player.autoIndices.has(head) || player.transitioning) return
    const next = player.entryIds[head]
    const held = this.#queued?.current === current && this.#queued.next === next
    if (held && (blendAnalysis.peek(player.tracks[head].ref) || player.blend.phase !== 'idle' ||
        player.durationMs - player.positionMs <= SWAP_GUARD_MS)) return
    const best = order.suggest(this.#elapsedMs + player.durationMs, this.#look, a => this.#score(cur.ref, a))
    if (!best) return
    const pos = indices.get(best)
    if (pos === undefined) return
    // Без карты оставляем исходную последовательность. Поздняя карта не перепишет
    // уже принятый переход или место, которое выбрал сам слушатель.
    if (at === pos || !blendAnalysis.peek(this.#refs.get(best)!)) {
      this.#queued = { current, next }
      return
    }
    const updated = player.order.slice()
    updated[at] = updated[pos]
    updated[pos] = head
    this.#queued = { current, next: player.entryIds[updated[at]] }
    player.order = updated
    player.saveNow()
  }

  #look = (id: string): PartyLook => {
    const ref = this.#refs.get(id)!
    const analysis = blendAnalysis.peek(ref) ?? null
    return { analysis, failed: !analysis && blendAnalysis.state(ref) === 'failed' }
  }

  /** Лучший план перехода текущий → кандидат, 0…1; посчитанное запоминается на пару. */
  #score(curRef: string, next: BlendAnalysis): number {
    const a = blendAnalysis.peek(curRef)
    if (!a) return UNKNOWN_SCORE
    const opts = { ...currentBlendSettings(), rateA: tempo.rate, linkedA: tempo.linked, rateB: 1, linkedB: tempo.linked }
    // сменились настройки сведения, скорость или оценки посреди сета — старые баллы не годятся
    const optsKey = JSON.stringify(opts)
    if (optsKey !== this.#scoresFor) {
      this.#scores = new Map()
      this.#scoresFor = optsKey
    }
    const key = JSON.stringify([curRef, a.version, next.ref, next.version])
    const known = this.#scores.get(key)
    if (known !== undefined) return known
    const score = plan(a, next, opts)[0]?.score ?? 0
    this.#scores.set(key, score)
    return score
  }

  #reset() {
    this.active = null
    this.#order = null
    this.#refs = new Map()
    this.#played = new Set()
    this.#queued = null
    this.#elapsedMs = 0
    this.#scores = new Map()
  }
}

export const party = new PartyStore()
