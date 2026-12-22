import { untrack } from 'svelte'
import { api, type Track } from '../../lib/api'
import { offline } from '../../lib/offline.svelte'
import { account } from '../../lib/account.svelte'
import { wave } from '../my-wave.svelte'
import { player } from '../player.svelte'
import { blendAnalysis } from './analyze.svelte'
import type { BlendAnalysis } from './analysis'
import { pickFixedTempoTracks, soundProfile } from './fixed-tempo-wave'
import { cancelRecommendationStart, startRecommendation } from '../recommendation-start'

export type FixedTempoStatus = 'idle' | 'loading' | 'active' | 'offline' | 'unavailable' | 'no-grid' | 'no-matches' | 'unsafe' | 'changed' | 'failed'

interface Session {
  id: string
  scope: string
  seed: Track
  probe: BlendAnalysis
  spare: Track[]
  unavailable: boolean
  seen: Set<string>
  identity: string
}

async function bounded<T>(work: Promise<T>, deadline: number): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined
  try {
    return await Promise.race([work, new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(new Error('tempo timeout')), Math.max(0, deadline - Date.now()))
    })])
  } finally { clearTimeout(timer) }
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
  private refilling: Session | null = null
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
    if (seed.available === false || !offline.allows(seed)) return result('unavailable')
    this.status = 'loading'
    try {
      const deadline = Date.now() + 25000
      await bounded(api.cacheTracks([seed]), deadline)
      if (!allowed()) return aborted()
      const prepared = seed.ref !== track ? await bounded(api.streamUrl(seed.ref, seed), deadline) : null
      if (!allowed()) return aborted()
      if (seed.ref !== track && !prepared) return result('unavailable')
      const probe = blendAnalysis.peek(seed.ref) ?? await bounded(blendAnalysis.request(seed.ref), deadline)
      if (!allowed()) return aborted()
      if (!probe || probe.ref !== seed.ref || !soundProfile(probe)) return result('no-grid')
      const id = nextId()
      const session: Session = { id, scope: `tempo:${id}`, seed, probe, spare: [], unavailable: false,
        seen: new Set([seed.ref]), identity: accountId }
      const tracks = await this.portion(session, allowed, deadline, true)
      if (!allowed()) return aborted()
      if (!tracks.length) return result(session.unavailable ? 'unavailable' : 'no-matches')
      if (prepared) {
        // Reuse the provisional media loader, including rollback on decoder failure.
        if (!await player.playShared(seed, prepared, identity, () => ownsStart() && !offline.on)) {
          return result(ownsStart() ? 'unavailable' : 'idle')
        }
        if (!ownsStart() || identity() !== accountId || player.current?.ref !== seed.ref || offline.on) return aborted()
      }
      if (!await player.launchFixedTempo(seed, tracks, session.scope, title, probe)) return failed('unsafe')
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

  private async portion(session: Session, currentRun: () => boolean, deadline: number, initial = false): Promise<Track[]> {
    const allowed = (t: Track) => t.available !== false && offline.allows(t) && !wave.isDisliked(t.ref) &&
      !session.seen.has(t.ref) && (initial || !player.upNext.some(u => u.ref === t.ref))
    const spare = session.spare.filter(allowed)
    if (spare.length) {
      const next = spare.splice(0, 2)
      session.spare = spare
      next.forEach(t => session.seen.add(t.ref))
      return next
    }
    const items = await bounded(wave.seedCandidates(session.seed, [...session.seen].slice(-256), session.id), deadline)
    if (!currentRun()) return []
    const pool = items.filter(allowed)
      .sort((a,b) => Number(!!blendAnalysis.peek(b.ref)) - Number(!!blendAnalysis.peek(a.ref))).slice(0, 12)
    if (!pool.length) {
      session.unavailable = items.some(t => t.available === false)
      return []
    }
    await bounded(api.cacheTracks(pool), deadline)
    if (!currentRun()) return []
    let ready: Track[] = []
    let open = true
    // Give the remaining probes a short chance to improve a usable first match.
    let grace: ReturnType<typeof setTimeout> | undefined
    let finish!: () => void
    const partial = new Promise<Track[]>(resolve => { finish = () => resolve(ready) })
    const byRef = new Map(pool.map(t => [t.ref, t]))
    const lookup = pickFixedTempoTracks({
      seed: session.probe, items: pool, seen: session.seen,
      current: !initial && player.current ? blendAnalysis.peek(player.current.ref) : undefined,
      canUse: allowed,
      analysis: async (ref) => {
        const item = byRef.get(ref)!
        if (!await api.streamUrl(ref, item).catch(() => null)) {
          session.unavailable = true
          return null
        }
        if (!open || !currentRun()) return null
        return blendAnalysis.peek(ref) ?? blendAnalysis.request(ref, 'party')
      },
      currentRun: () => open && currentRun(),
      ready: items => {
        ready = items
        grace ??= setTimeout(finish, 500)
      },
    })
    try {
      ready = await bounded(Promise.race([lookup, partial]), deadline)
    } catch (error) {
      if (!ready.length) throw error
    } finally { open = false; clearTimeout(grace) }
    if (!currentRun()) return []
    const candidates = ready.filter(allowed)
    const next = candidates.splice(0, 2)
    next.forEach(t => session.seen.add(t.ref))
    session.spare = candidates
    return next
  }

  private async refill(session: Session) {
    if (this.refilling === session || this.exhausted || this.status === 'loading') return
    this.refilling = session
    const ref = player.current?.ref, intent = player.recommendationIntentGeneration
    const version = this.version
    const allowed = () => this.version === version && player.context === session.scope &&
      identity() === session.identity && !offline.on && player.current?.ref === ref &&
      intent === player.recommendationIntentGeneration
    try {
      const tracks = await this.portion(session, allowed, Date.now() + 25000)
      if (!allowed()) return
      // A checked background portion is not a newer user intent. It belongs
      // at the tail of this scope only; `allowed` was rechecked after preparation.
      if (tracks.length) await player.addToQueue(tracks, false, false, true)
      else this.exhausted = true
    } catch {
      // Keep playing the checked entries and allow another attempt when the queue advances.
    } finally {
      if (this.refilling === session) this.refilling = null
    }
  }
}

export const fixedTempoWave = new FixedTempoWave()
