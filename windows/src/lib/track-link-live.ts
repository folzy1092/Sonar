import { invoke } from '@tauri-apps/api/core'
import { listen } from '@tauri-apps/api/event'
import { router } from '../app/router.svelte'
import { player } from '../player/player.svelte'
import { account } from './account.svelte'
import { api, type StreamUrl, type Track } from './api'
import { t } from './i18n.svelte'
import { offline } from './offline.svelte'
import { toast } from './toast.svelte'
import { trackMenu } from './menu.svelte'
import { trackOpener } from './track-link'

async function exactTrack(ref: string): Promise<Track | undefined> {
  if (offline.on) return (await api.offlineTracks()).find(tr => tr.ref === ref)
  if (player.current?.ref === ref && player.settledRef(ref)) return player.current
  const cached = (await api.cachedTracks([ref])).find(tr => tr.ref === ref && tr.available)
  if (cached) return cached
  const [service, id] = ref.split(':')
  if (service === 'sc' || service === 'ym') return (await api.fillTracks([ref])).tracks.find(tr => tr.ref === ref)
  const url = service === 'sp' ? 'https://open.spotify.com/track/' + id : 'https://youtu.be/' + id
  const item = await api.resolveLink(url)
  return item.kind === 'track' ? item.track : undefined
}

export async function watchSharedTracks(): Promise<void> {
  await offline.init()
  const open = trackOpener(async ref => {
    const mode = offline.on
    const track = await exactTrack(ref)
    if (!track?.available || track.ref !== ref || !offline.allows(track) || mode !== offline.on) return undefined
    // streamUrl uses the existing local-first backend. The first play consumes this exact reply.
    const stream: StreamUrl | null = player.settledRef(ref) || player.sharedSessionProtected ? null : await api.streamUrl(ref, track)
    return { ref, available: true, track, stream, offline: mode }
  }, async (hit, latest) => {
    if (player.sharedSessionProtected) {
      // The room, live mix or recap owns playback. Keep it intact and show the actual record.
      trackMenu.open({ track: hit.track }, innerWidth / 2, innerHeight / 2)
    } else if (player.settledRef(hit.ref)) {
      if (!player.playing && !player.loading) void player.play()
      router.go('player')
    } else if (hit.stream) {
      const ok = await player.playShared(hit.track, hit.stream, () => account.user?.id ?? null, () => latest() && hit.offline === offline.on)
      if (latest()) {
        if (ok) router.go('player')
        else toast.show(t('Трек не найден'))
      }
    } else if (latest()) toast.show(t('Трек не найден'))
  }, () => toast.show(t('Трек не найден')),
    () => JSON.stringify([account.user?.id ?? null, player.intentGeneration]),
    hit => hit.offline === offline.on && offline.allows(hit.track))
  // Register before draining: warm launches during startup are never lost. IPC reads are ordered, lookups overlap.
  let reading = Promise.resolve()
  const drain = () => {
    reading = reading.then(async () => {
      const ref = await invoke<string | null>('take_shared_track')
      if (ref) void open(ref)
    }).catch(() => {})
  }
  await listen('shared-track:ready', drain)
  drain()
}
