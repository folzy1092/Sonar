import { invoke } from '@tauri-apps/api/core'
import { listen } from '@tauri-apps/api/event'
import { router } from '../app/router.svelte'
import { player } from '../player/player.svelte'
import { account } from './account.svelte'
import { api, type Track } from './api'
import { t } from './i18n.svelte'
import { offline } from './offline.svelte'
import { toast } from './toast.svelte'
import { trackOpener } from './track-link'

async function exactTrack(ref: string): Promise<Track | undefined> {
  if (offline.on) return (await api.offlineTracks()).find(tr => tr.ref === ref)
  if (player.current?.ref === ref) return player.current
  const cached = (await api.cachedTracks([ref])).find(tr => tr.ref === ref && tr.available)
  if (cached) return cached
  const [service, id] = ref.split(':')
  if (service === 'sc' || service === 'ym') return (await api.fillTracks([ref])).tracks.find(tr => tr.ref === ref)
  const url = service === 'sp' ? 'https://open.spotify.com/track/' + id : 'https://youtu.be/' + id
  const item = await api.resolveLink(url)
  return item.kind === 'track' ? item.track : undefined
}

export async function watchSharedTracks(): Promise<void> {
  const open = trackOpener(async ref => {
    const track = await exactTrack(ref)
    if (!track?.available || track.ref !== ref) return undefined
    if (player.current?.ref !== ref && !offline.on) await api.streamUrl(ref, track)
    return track
  }, tr => {
    if (player.current?.ref === tr.ref) { if (!player.playing && !player.loading) void player.play() }
    else void player.playList([tr], 0, null)
    router.go('player')
  }, () => toast.show(t('Трек не найден')), () => account.user?.id ?? null)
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
