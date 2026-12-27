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
import { sharedLinkDrain, sharedLinkOpener, trackOpener } from './track-link'
import { matchesMoment, validMoment, type TrackMoment } from './dm/moment'
import { importScopeEpoch } from './import-scope'

export async function exactTrack(ref: string, latest: () => boolean): Promise<Track | undefined> {
  if (offline.on) return (await api.offlineTracks()).find(tr => tr.ref === ref)
  if (player.current?.ref === ref && player.settledRef(ref)) return player.current
  const cached = (await api.cachedTracks([ref])).find(tr => tr.ref === ref && tr.available)
  if (!latest()) return undefined
  if (cached) return cached
  const [service, id] = ref.split(':')
  if (service === 'sc' || service === 'ym') return (await api.fillTracks([ref])).tracks.find(tr => tr.ref === ref)
  const url = service === 'sp' ? 'https://open.spotify.com/track/' + id : 'https://youtu.be/' + id
  const item = await api.resolveLink(url)
  return item.kind === 'track' ? item.track : undefined
}

export async function watchSharedLinks(): Promise<void> {
  await offline.init()
  const accountScope = () => JSON.stringify([account.user?.id ?? null, importScopeEpoch()])
  const openTrack = trackOpener(async (ref, latest) => {
    const mode = offline.on
    const track = await exactTrack(ref, latest)
    if (!latest() || !track?.available || track.ref !== ref || !offline.allows(track) || mode !== offline.on) return undefined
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
      const ok = await player.playShared(hit.track, hit.stream, accountScope, () => latest() && hit.offline === offline.on)
      if (latest()) {
        if (ok) router.go('player')
        else toast.show(t('Трек не найден'))
      }
    } else if (latest()) toast.show(t('Трек не найден'))
  }, () => toast.show(t('Трек не найден')),
    () => JSON.stringify([accountScope(), player.intentGeneration]),
    hit => hit.offline === offline.on && offline.allows(hit.track))
  // Register before draining: warm launches during startup are never lost. IPC reads are ordered, lookups overlap.
  const open = sharedLinkOpener(openTrack, code => router.go('shared', code))
  const drain = sharedLinkDrain(() => invoke('take_shared_link'), open, accountScope)
  await listen('shared-link:ready', drain)
  drain()
}

/** Клик по времени заново разрешает источник. Запоздавшая проверка не переключает открытый диалог. */
export async function openMoment(moment: TrackMoment, current: () => boolean, fromStart = false) {
  if (!validMoment(moment)) return
  const scope = () => JSON.stringify([account.sessionGeneration, importScopeEpoch(), offline.on])
  const owner = scope(), generation = player.intentGeneration
  const latest = () => current() && owner === scope() && generation === player.intentGeneration
  try {
    const track = await exactTrack(moment.ref, latest)
    if (!latest()) return
    if (!track?.available || track.ref !== moment.ref || !offline.allows(track)) throw new Error()
    if (player.sharedSessionProtected) return trackMenu.open({track}, innerWidth / 2, innerHeight / 2)
    const stream = await api.streamUrl(track.ref, track)
    if (!latest()) return
    if (!fromStart && !matchesMoment(moment, track.ref, track.duration_ms, !!stream.via || !!stream.preview ||
        (!!stream.source && !track.ref.startsWith(stream.source + ':')))) {
      toast.show(t('Версия или длительность трека отличается'), 9000, {
        label: t('Слушать с начала'),
        run: () => latest() && openMoment(moment, current, true),
      })
      return
    }
    const ok = await player.playShared(track, stream, scope, latest, fromStart ? 0 : moment.at)
    if (latest() && !ok) toast.show(t('Трек не найден'))
  } catch {
    if (latest()) toast.show(t('Трек не найден'))
  }
}
