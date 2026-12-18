import { invoke } from '@tauri-apps/api/core'
import { account } from './account.svelte'
import { api } from './api'
import { offline } from './offline.svelte'
import { isTauri } from './tauri'
import {
  enqueueServiceEvent, isArtistSource, pendingEvents, searchArtistOptions, starterFromLikes,
  type ArtistDecision, type ArtistOption, type ServiceEvent, type StarterArtist, type ArtistSource,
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
  private events: ServiceEvent[] = []
  private running: Promise<void> | null = null
  private epoch = 0

  private key(id: string, what: string): string { return `sonar.firstArtists.${id}.${what}` }

  selectAccount(id: string | null) {
    if (this.accountId === id) return
    this.epoch++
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
    return this.decision?.status === 'pending' ? this.decision.pendingService : null
  }

  request() {
    this.requested = true
    if (this.accountId) local.write(this.key(this.accountId, 'requested'), '1')
    void this.refresh()
  }

  /** A service event follows a successful explicit connect/disconnect, never the status poll. */
  serviceEvent(id: string | null, source: string, connected: boolean) {
    if (!id || id !== account.user?.id || !isArtistSource(source) || !isTauri) return
    this.selectAccount(id)
    this.events = enqueueServiceEvent(this.events, { source, connected })
    local.write(this.key(id, 'events'), JSON.stringify(this.events))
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
            const response = await invoke<ArtistDecision>('starter_artists_service', { ...event })
            if (!active()) return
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

  async submit(options: readonly ArtistOption[]) {
    const id = this.accountId
    if (!id || id !== account.user?.id || this.saving || offline.on || !isTauri) return
    if (options.length && !this.source) return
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
      if (options.length && this.source !== source) return
      const response = await invoke<ArtistDecision>('starter_artists_commit', { artists })
      if (epoch === this.epoch && id === account.user?.id) this.accept(response)
    } catch {
      if (epoch === this.epoch) this.failed = options.length > 0
    } finally {
      if (epoch === this.epoch) this.saving = false
    }
    if (epoch === this.epoch && this.failed) void this.refresh()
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
