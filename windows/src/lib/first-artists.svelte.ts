import { invoke } from '@tauri-apps/api/core'
import { account } from './account.svelte'
import { api } from './api'
import { offline } from './offline.svelte'
import { isTauri } from './tauri'
import {
  enqueueServiceEvent, isArtistSource, pendingEvents, searchArtistOptions, serviceRevision, starterFromLikes,
  type ArtistDecision, type ArtistOption, type ServiceEvent, type ServiceChange, type StarterArtist, type ArtistSource,
} from './first-artists'

const local = {
  read(key: string) { try { return localStorage.getItem(key) } catch { return null } },
  write(key: string, value: string) { try { localStorage.setItem(key, value) } catch { /* use the session state */ } },
}

class FirstArtists {
  accountId = $state<string | null>(null)
  decision = $state<ArtistDecision | null>(null)
  requested = $state(false)
  saving = $state(false)
  failed = $state(false)
  pendingSkip = $state(false)
  connected = $state<ArtistSource[]>([])
  private events = $state<ServiceEvent[]>([])
  private running: Promise<void> | null = null
  private epoch = 0
  private eventSerial = 0
  private changes = new Map<ArtistSource, number>()

  private key(id: string, what: string): string { return `sonar.firstArtists.${id}.${what}` }

  selectAccount(id: string | null) {
    if (this.accountId === id) return
    this.epoch++
    this.changes.clear()
    this.running = null
    this.saving = false
    this.failed = false
    this.decision = null
    this.connected = []
    this.requested = id !== null && local.read(this.key(id, 'requested')) === '1'
    this.pendingSkip = id !== null && local.read(this.key(id, 'skip')) === '1'
    this.events = id === null ? [] : pendingEvents(local.read(this.key(id, 'events')))
    this.accountId = id
  }

  private accept(state: ArtistDecision) {
    this.decision = state
    if (state.status !== 'pending' && this.accountId) {
      this.requested = false
      this.pendingSkip = false
      local.write(this.key(this.accountId, 'requested'), '')
      local.write(this.key(this.accountId, 'skip'), '')
    }
  }

  get source(): ArtistSource | null {
    return this.decision?.status === 'pending' && Number.isSafeInteger(this.decision.connectionGeneration)
      && !this.events.some((event) => event.source === this.decision?.pendingService)
      ? this.decision.pendingService : null
  }

  get generation(): number | null {
    return this.source ? this.decision?.connectionGeneration ?? null : null
  }

  request() {
    this.requested = true
    if (this.accountId) local.write(this.key(this.accountId, 'requested'), '1')
    void this.refresh()
  }

  /** Capture the revision before opening the provider flow, not when a late callback completes. */
  beginServiceChange(id: string | null, source: string): ServiceChange | null {
    if (!id || id !== account.user?.id || !isArtistSource(source) || !isTauri) return null
    this.selectAccount(id)
    const serial = ++this.eventSerial
    this.changes.set(source, serial)
    return { id, source, rev: serviceRevision(this.decision, this.events, source), serial }
  }

  cancelServiceChange(change: ServiceChange | null) {
    if (change && change.id === this.accountId && change.serial === this.changes.get(change.source)) {
      this.changes.delete(change.source)
    }
  }

  serviceEvent(change: ServiceChange | null, connected: boolean) {
    if (!change || change.id !== account.user?.id || change.id !== this.accountId ||
        change.serial !== this.changes.get(change.source)) return
    this.changes.delete(change.source)
    this.events = enqueueServiceEvent(this.events, { source: change.source, connected, expectedGeneration: change.rev })
    local.write(this.key(change.id, 'events'), JSON.stringify(this.events))
    void this.refresh()
  }

  refresh(): Promise<void> {
    const id = this.accountId
    if (!id || !isTauri || offline.on || id !== account.user?.id || this.saving) return Promise.resolve()
    if (this.running) return this.running
    const epoch = this.epoch
    const active = () => this.epoch === epoch && id === account.user?.id && !offline.on
    this.running = (async () => {
      try {
        const [state, status] = await Promise.all([
          invoke<ArtistDecision>('starter_artists_state'),
          api.servicesStatus(),
        ])
        if (!active()) return
        this.accept(state)
        this.connected = ([
          ['sc', status.soundcloud], ['ym', status.yandex], ['sp', status.spotify], ['yt', status.youtube],
        ] as const).filter(([, service]) => service.connected).map(([source]) => source)
        while (active() && this.events.length) {
          const event = this.events[0]
          if (this.decision?.status === 'pending') {
            const response = await invoke<ArtistDecision | null>('starter_artists_service', { ...event })
            if (!active()) return
            if (response === null) {
              // This operation belonged to an older provider connection. Dependent queued revisions are stale too.
              this.events = this.events.filter((e) => e.source !== event.source)
              local.write(this.key(id, 'events'), JSON.stringify(this.events))
              const synced = await invoke<ArtistDecision>('starter_artists_state')
              if (!active()) return
              this.accept(synced)
              continue
            }
            this.accept(response)
          }
          this.events = this.events.slice(1)
          local.write(this.key(id, 'events'), JSON.stringify(this.events))
        }
        if (active() && this.pendingSkip && this.decision?.status === 'pending') {
          const response = await invoke<ArtistDecision>('starter_artists_commit', { artists: [] })
          if (active()) this.accept(response)
        }
      } catch {
        // Old servers and temporary outages must not prevent starting the player or the usual tips.
      }
    })().finally(() => { if (this.epoch === epoch) this.running = null })
    return this.running
  }

  /** Explicit skip is durable even before the next online state refresh. */
  skipForAccount() {
    const id = this.accountId
    if (!id || id !== account.user?.id || !isTauri || this.saving) return
    if (this.decision && this.decision.status !== 'pending') return
    this.pendingSkip = true
    local.write(this.key(id, 'skip'), '1')
    void this.refresh()
  }

  async submit(options: readonly ArtistOption[], expected: number | null = null) {
    const id = this.accountId
    if (!id || id !== account.user?.id || this.saving || offline.on || !isTauri) return
    if (options.length && (!this.source || this.changes.has(this.source) || expected === null || expected !== this.generation)) return
    const epoch = this.epoch
    const source = this.source
    this.saving = true
    this.failed = false
    if (!options.length) {
      this.pendingSkip = true
      local.write(this.key(id, 'skip'), '1')
    }
    const artists: StarterArtist[] = options.map(({ ref, name, source }) => ({ ref, name, source }))
    try {
      await this.running
      if (epoch !== this.epoch || id !== account.user?.id || offline.on) return
      if (options.length && (this.source !== source || this.generation !== expected)) return
      const response = await invoke<ArtistDecision>('starter_artists_commit', { artists, connectionGeneration: expected })
      if (epoch === this.epoch && id === account.user?.id) this.accept(response)
    } catch {
      if (epoch === this.epoch) this.failed = options.length > 0
    } finally {
      if (epoch === this.epoch) this.saving = false
    }
    if (epoch === this.epoch && this.failed) void this.refresh()
  }

  get selected(): StarterArtist[] {
    return this.accountId && this.accountId === account.user?.id && this.decision?.status === 'selected'
      ? this.decision.artists : []
  }

  async samples(artists: readonly StarterArtist[]) {
    const id = this.accountId
    const sources = [...new Set(artists.map((a) => a.source))]
    const bySource = new Map(await Promise.all(sources.map(async (source) =>
      [source, await invoke<Parameters<typeof starterFromLikes>[0]>('starter_artists_likes', { source }).catch(() => [])] as const,
    )))
    if (id !== account.user?.id || offline.on) return []
    const disliked = new Set(await api.dislikedRefs().catch(() => []))
    const rows = await Promise.all(artists.map(async (artist) => {
      const match = (track: Parameters<typeof starterFromLikes>[0][number]) =>
        track.available && !disliked.has(track.ref) && track.artists.some((a) => a.ref === artist.ref)
      const liked = bySource.get(artist.source)?.find(match)
      const page = liked ? null : await api.artistPage(artist.ref).catch(() => null)
      const track = liked ?? page?.top.find(match)
      return track ? { track, artist: { ref: artist.ref, name: artist.name,
        avatar_url: track.artists.find((a) => a.ref === artist.ref)?.avatar_url ?? page?.artist.avatar_url ?? null } } : null
    }))
    return id === account.user?.id && !offline.on ? rows.filter((a) => a !== null) : []
  }

  async remove(artist: StarterArtist): Promise<boolean> {
    const id = this.accountId
    if (!id || id !== account.user?.id || offline.on || this.saving || !isTauri) return false
    const epoch = this.epoch
    this.saving = true
    try {
      await this.running
      if (epoch !== this.epoch || id !== account.user?.id) return false
      const result = await invoke<ArtistDecision>('starter_artists_remove', { source: artist.source, artistRef: artist.ref })
      if (epoch !== this.epoch || id !== account.user?.id) return false
      this.accept(result)
      return true
    } catch { return false }
    finally { if (epoch === this.epoch) this.saving = false }
  }

  likes(source: ArtistSource) {
    return invoke<Parameters<typeof starterFromLikes>[0]>('starter_artists_likes', { source }).then((tracks) => starterFromLikes(tracks, source))
  }

  async search(query: string, source: ArtistSource): Promise<ArtistOption[]> {
    const [artists, tracks] = await Promise.allSettled([api.searchMore(query, source, 12), api.search(query, source, 24)])
    if (artists.status === 'rejected' && tracks.status === 'rejected') throw artists.reason
    const list = searchArtistOptions(
      artists.status === 'fulfilled' ? artists.value.artists : [],
      // SoundCloud track results credit the uploader; dedicated artist search returns real profiles.
      tracks.status === 'fulfilled' && source !== 'sc' ? tracks.value : [], source,
    )
    // Fill an example for identically named entries from that artist's own catalogue (bounded by the result cap).
    const repeated = new Set(list.filter((a, i) => list.some((b, j) => i !== j && b.name.toLowerCase() === a.name.toLowerCase())).map((a) => a.ref))
    return Promise.all(list.map(async (a) => {
      if (a.example || !repeated.has(a.ref)) return a
      const page = await api.artistPage(a.ref).catch(() => null)
      return { ...a, example: page?.top.find((track) => track.available)?.title ?? '' }
    }))
  }
}

export const firstArtists = new FirstArtists()
