import { untrack } from 'svelte'
import { api, type Track } from '../../lib/api'
import { offline } from '../../lib/offline.svelte'
import { account } from '../../lib/account.svelte'
import { wave } from '../my-wave.svelte'
import { player } from '../player.svelte'
import { blendAnalysis } from './analyze.svelte'
import type { BlendAnalysis } from './analysis'
import { makeFixedTempoTarget, type FixedTempoTarget } from './fixed-tempo'
import { pickFixedTempoTracks } from './fixed-tempo-wave'
import { cancelRecommendationStart, startRecommendation } from '../recommendation-start'

export type FixedTempoStatus = 'idle' | 'loading' | 'active' | 'offline' | 'start-seed' | 'no-grid' | 'no-matches' | 'unsafe' | 'changed' | 'failed'

interface Session {
  id: string
  scope: string
  seed: Track
  probe: BlendAnalysis
  target: FixedTempoTarget
  seen: Set<string>
  identity: string
}

function identity() {
  return String(account.user?.id ?? account.signedIn)
}

function nextId() {
  return crypto.randomUUID?.() ?? `${Date.now()}-${Math.random().toString(36).slice(2)}`
}

class FixedTempoWave {
  status = $state<FixedTempoStatus>('idle')
  private session = $state.raw<Session | null>(null)
  private version = 0
  private watching = false
  private refilling = false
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
          untrack(() => void this.refill(session))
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
    const intent = player.recommendationIntentGeneration
    // Protect explicit queue edits without treating a system append as a change of intent.
    const ownsStart = () => !signal.aborted && version === this.version
    const sameTrack = () => accountId === identity() && context === player.context && track === player.current?.ref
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
    const failed = (status: 'failed' | 'unsafe'): FixedTempoStatus =>
      !ownsStart() ? 'idle' : result(offline.on ? 'offline' : status)
    if (offline.on) return result('offline')
    if (seed.ref !== player.current?.ref) return result('start-seed')
    this.status = 'loading'
    try {
      await api.cacheTracks([seed])
      if (!allowed()) return aborted()
      const [probe, rate] = await Promise.all([blendAnalysis.request(seed.ref), player.fixedTempoSeedRate(seed.ref)])
      if (!allowed()) return aborted()
      const target = probe && makeFixedTempoTarget(probe, rate)
      if (!probe || !target) return result('no-grid')
      const id = nextId()
      const session: Session = { id, scope: `tempo:${id}`, seed, probe, target, seen: new Set([seed.ref]), identity: accountId }
      const tracks = await this.portion(session, allowed)
      if (!allowed()) return aborted()
      if (!tracks.length) return result('no-matches')
      // Recheck manual changes made while probes were loading. Do not change the queue on stale input.
      const currentRate = await player.fixedTempoSeedRate(seed.ref)
      if (!allowed()) return aborted()
      if (Math.abs(currentRate - rate) > 1e-4) return failed('unsafe')
      if (!await player.launchFixedTempo(seed, tracks, session.scope, title, rate)) return failed('unsafe')
      if (!ownsStart()) return 'idle'
      if (player.context !== session.scope) return result('changed')
      this.session = session
      this.exhausted = false
      return result('active')
    } catch {
      return failed('failed')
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
    const items = await wave.seedCandidates(session.seed, [...session.seen].slice(-256), session.id)
    if (!currentRun()) return []
    const allowed = items.filter(offline.allows)
    if (!allowed.length) return []
    await api.cacheTracks(allowed.slice(0, 12))
    if (!currentRun()) return []
    return pickFixedTempoTracks({
      target: session.target, seed: session.probe, items: allowed, seen: session.seen,
      current: player.current ? blendAnalysis.peek(player.current.ref) : undefined,
      canUse: offline.allows,
      analysis: (ref) => blendAnalysis.request(ref, 'party'),
      currentRun,
    })
  }

  private async refill(session: Session) {
    if (this.refilling || this.exhausted || this.status === 'loading') return
    this.refilling = true
    const version = this.version
    const allowed = () => this.version === version && player.context === session.scope &&
      identity() === session.identity && !offline.on
    try {
      const tracks = await this.portion(session, allowed)
      if (!allowed()) return
      // A checked background portion is not a newer user intent. It belongs
      // at the tail of this scope only; `allowed` was rechecked after preparation.
      if (tracks.length) await player.addToQueue(tracks, false, false, true)
      else this.exhausted = true
    } catch {
      // Keep playing the checked entries and allow another attempt when the queue advances.
    } finally {
      this.refilling = false
    }
  }
}

export const fixedTempoWave = new FixedTempoWave()
