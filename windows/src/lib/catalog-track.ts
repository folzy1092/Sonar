import { api, type Track } from './api'
import { isShareService, validId } from './share-link'
import { removedTracks } from './removed-tracks.svelte'

/** Запрос той же версии у исходного сервиса, без фонового запуска потока. */
export async function catalogTrack(ref: string): Promise<Track | undefined> {
  const [service, id] = ref.split(':')
  if (service === 'sc' || service === 'ym') return (await api.fillTracks([ref])).tracks.find(tr => tr.ref === ref)
  const url = service === 'sp' ? 'https://open.spotify.com/track/' + id : 'https://youtu.be/' + id
  const item = await api.resolveLink(url)
  return item.kind === 'track' ? item.track : undefined
}

/** Старая карточка друга и кэш обложек не доказывают, что запись всё ещё доступна. */
export async function inboxTrack(ref: string): Promise<Track | undefined> {
  const [service, id, ...extra] = ref.split(':')
  if (extra.length || !isShareService(service) || !validId(service, id) || removedTracks.refs.has(ref)) return
  const track = await catalogTrack(ref)
  return track?.available && track.ref === ref && !removedTracks.refs.has(ref) ? track : undefined
}
