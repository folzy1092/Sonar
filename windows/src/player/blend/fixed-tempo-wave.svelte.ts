import { untrack } from 'svelte'
import { api, type Track } from '../../lib/api'
import { offline } from '../../lib/offline.svelte'
import { isRemovedError } from '../../lib/removed-tracks.svelte'
import { isFallbackError } from '../../lib/services'
import { account } from '../../lib/account.svelte'
import { wave } from '../my-wave.svelte'
import { player } from '../player.svelte'
import { blendAnalysis } from './analyze.svelte'
import type { BlendAnalysis } from './analysis'
import { makeFixedTempoTarget, type FixedTempoTarget } from './fixed-tempo'
import { pickFixedTempoTracks, rhythmProfile } from './fixed-tempo-wave'
import { cancelRecommendationStart, startRecommendation } from '../recommendation-start'

export type FixedTempoStatus = 'idle' | 'loading' | 'active' | 'offline' | 'unavailable' | 'no-grid' | 'no-matches' | 'unsafe' | 'changed' | 'failed'

interface Session {
  id: string
  scope: string
  seed: Track
  probe: BlendAnalysis
  target?: FixedTempoTarget
  seen: Set<string>
  identity: string
}

function identity() {
  return `${account.sessionGeneration}:${account.user?.id ?? account.signedIn}`
}

function entryId() {
  return player.entryIds[player.order[player.pos]]
}

function nextId() {
  return crypto.randomUUID?.() ?? `${Date.now()}-${Math.random().toString(36).slice(2)}`
}

async function bounded<T>(work: Promise<T>, ms = 12_000): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined
  try {
    return await Promise.race([work, new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(new Error('tempo timeout')), ms)
    })])
  } finally { clearTimeout(timer) }
}

class FixedTempoWave {
  status = $state<FixedTempoStatus>('idle')
  private session = $state.raw<Session | null>(null)
  private version = 0
  private watching = false
  private refilling?: { session: Session; entry: number; intent: number; version: number }
  private exhausted = false

  get active(): boolean {
    return this.session !== null && player.context === this.session.scope
  }

  get bpm(): number | null {
    return this.active ? player.fixedTempoPlaying : null
  }

  private init() {
    if (this.watching) return
    this.watching = true
    $effect.root(() => {
      $effect(() => {
        const session = this.session
        const active = this.active
        const left = player.upNext.length
        const online = !offline.on
        const who = identity()
        const loading = this.status === 'loading'
        if (!session || loading) return
        if (!active || who !== session.identity) {
          untrack(() => this.stop())
        } else if (online && left < 2) {
          const entry = entryId()
          untrack(() => void this.refill(session, entry))
        }
      })
    })
  }

  start(seed: Track, title: string): Promise<FixedTempoStatus> {
    return startRecommendation<FixedTempoStatus>('tempo', 'idle', signal => this.prepare(seed, title, signal),
      () => { if (this.status === 'loading') this.status = 'idle' })
  }

  private async prepare(seed: Track, title: string, signal: AbortSignal): Promise<FixedTempoStatus> {
    this.init()
    const version = ++this.version
    const accountId = identity()
    const context = player.context
    const track = player.current?.ref
    const entry = entryId()
    const intent = player.recommendationIntentGeneration
    // Protect explicit queue edits without treating a system append as a change of intent.
    const ownsStart = () => !signal.aborted && version === this.version
    const sameTrack = () => accountId === identity() && context === player.context && track === player.current?.ref && entry === entryId()
    const unchanged = () => ownsStart() && sameTrack() && intent === player.recommendationIntentGeneration
    const allowed = () => unchanged() && !offline.on
    const result = (status: FixedTempoStatus): FixedTempoStatus => {
      if (ownsStart()) this.status = status
      return status
    }
    // Silent 'idle' only when this run was replaced by a newer start() or stopped by the user.
    const aborted = (): FixedTempoStatus =>
      result(!ownsStart() ? 'idle' : offline.on ? 'offline' : sameTrack() ? 'unsafe' : 'changed')
    // A failure of a run the user already cancelled stays silent; a failure caused by going offline says so.
    const failed = (status: 'failed' | 'unsafe' | 'unavailable'): FixedTempoStatus =>
      !ownsStart() ? 'idle' : result(offline.on ? 'offline' : status)
    if (offline.on) return result('offline')
    if (seed.available === false || !offline.allows(seed)) return result('unavailable')
    this.status = 'loading'
    try {
      await bounded(api.cacheTracks([seed]))
      if (!allowed()) return aborted()
      const stream = seed.ref !== track ? await bounded(api.streamUrl(seed.ref, seed)) : undefined
      if (!allowed()) return aborted()
      const probe = blendAnalysis.peek(seed.ref) ?? await bounded(blendAnalysis.request(seed.ref))
      if (!allowed()) return aborted()
      if (!probe || probe.ref !== seed.ref || !rhythmProfile(probe)) return result('no-grid')
      const target = makeFixedTempoTarget(probe, 1)
      const id = nextId()
      const session: Session = { id, scope: `tempo:${id}`, seed, probe, target, seen: new Set([seed.ref]), identity: accountId }
      const tracks = await this.portion(session, allowed)
      if (!allowed()) return aborted()
      if (!tracks.length) return result('no-matches')
      const latest = () => ownsStart() && accountId === identity() && !offline.on
      if (!await player.launchFixedTempo(seed, tracks, session.scope, title, target,
        stream ? { stream, latest } : undefined)) return failed('unsafe')
      if (!ownsStart()) return 'idle'
      if (player.context !== session.scope) return result('changed')
      this.session = session
      this.exhausted = false
      return result('active')
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error)
      return failed(isFallbackError(seed.ref, error) || isRemovedError(seed.ref, message) ? 'unavailable' : 'failed')
    }
  }

  stop() {
    cancelRecommendationStart('tempo')
    ++this.version
    this.session = null
    this.exhausted = false
    player.endFixedTempo()
    this.status = 'idle'
  }

  private async portion(session: Session, currentRun: () => boolean): Promise<Track[]> {
    const items = await bounded(wave.seedCandidates(session.seed, [...session.seen].slice(-256), session.id))
    if (!currentRun()) return []
    const allowed = items.filter(item => item.available !== false && !session.seen.has(item.ref) && offline.allows(item))
      .sort((a, b) => Number(!!blendAnalysis.peek(b.ref)) - Number(!!blendAnalysis.peek(a.ref)))
    if (!allowed.length) return []
    await bounded(api.cacheTracks(allowed.slice(0, 12)))
    if (!currentRun()) return []
    let failed = false
    const tail = player.upNext.at(-1)
    const tracks = await pickFixedTempoTracks({
      target: session.target, seed: session.probe, items: allowed, seen: session.seen,
      current: player.context === session.scope && player.current
        ? (tail && blendAnalysis.peek(tail.ref)) ?? blendAnalysis.peek(player.current.ref) : undefined,
      canUse: offline.allows,
      analysis: async (ref) => blendAnalysis.peek(ref) ?? await bounded(blendAnalysis.request(ref, 'party')).catch(() => {
        failed = true
        return null
      }),
      currentRun,
    })
    if (currentRun() && !tracks.length && failed) throw new Error('tempo analysis failed')
    return tracks
  }

  private async refill(session: Session, entry = entryId()) {
    if (this.exhausted || this.status === 'loading' || !player.current) return
    const version = this.version
    const intent = player.recommendationIntentGeneration
    const pending = this.refilling
    if (pending?.session === session && pending.entry === entry && pending.intent === intent && pending.version === version) return
    const request = { session, entry, intent, version }
    const allowed = () => this.version === version && this.session === session && player.context === session.scope &&
      identity() === session.identity && !offline.on && entry === entryId() && intent === player.recommendationIntentGeneration
    if (!allowed()) return
    this.refilling = request
    try {
      // Отменённая порция не должна помечать кандидатов просмотренными.
      const seen = new Set(session.seen)
      for (const track of player.upNext) seen.add(track.ref)
      const tracks = await this.portion({ ...session, seen }, () => this.refilling === request && allowed())
      if (this.refilling !== request || !allowed()) return
      session.seen = seen
      // A checked background portion is not a newer user intent. It belongs
      // at the tail of this scope only; `allowed` was rechecked after preparation.
      if (tracks.length) await player.addToQueue(tracks, false, false, true)
      else this.exhausted = true
    } catch {
      // Keep playing the checked entries and allow another attempt when the queue advances.
    } finally {
      if (this.refilling === request) this.refilling = undefined
    }
  }
}

export const fixedTempoWave = new FixedTempoWave()
