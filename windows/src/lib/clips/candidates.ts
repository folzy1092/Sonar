// Ответ сервера или гостевого каталога YouTube Music → кандидаты для match.ts.
// Метка «клип» ставится по уликам самого ролика (подпись «Official Video», «клип»; канал исполнителя в категории
// «Музыка»), а не по одному факту, что ролик нашёлся: сомнительное уходит в ручной выбор (SONAR_1_2_0 §3).
import { validId } from '../share-link'
import { normalizeName } from '../unified-search'
import type { ClipCandidate, ClipRecording } from './match'

export interface ServerClip {
  id: string
  title: string
  channel: string
  duration_s: number
  category: string | null
  embeddable?: boolean
  syndicated?: boolean
  source?: 'youtube-music'
  artists?: string[]
}

const MAX_ITEMS = 20
const str = (v: unknown, max: number) => (typeof v === 'string' && v.length <= max ? v : undefined)

/** Ответ сервера → проверенные строки; всё, что не по договору, отбрасывается. */
export function serverClips(raw: unknown): ServerClip[] {
  const items = raw && typeof raw === 'object' && 'items' in raw && Array.isArray(raw.items) ? raw.items : []
  const out: ServerClip[] = []
  for (const row of items.slice(0, MAX_ITEMS)) {
    if (!row || typeof row !== 'object') continue
    const r = row as Record<string, unknown>
    const id = r.id, title = str(r.title, 300), channel = str(r.channel, 200)
    const duration = typeof r.duration_s === 'number' && Number.isFinite(r.duration_s) && r.duration_s > 0 ? Math.round(r.duration_s) : 0
    if (!validId('yt', id) || !title || channel === undefined || !duration) continue
    if (r.source === 'youtube-music') {
      const artists = Array.isArray(r.artists)
        ? r.artists.slice(0, 8).map(a => str(a, 200)).filter((a): a is string => !!a) : []
      out.push({ id, title, channel, duration_s: duration, category: null, source: r.source, artists })
      continue
    }
    out.push({ id, title, channel, duration_s: duration, category: typeof r.category === 'string' ? r.category : null,
      embeddable: r.embeddable === true, syndicated: r.syndicated === true })
  }
  return out
}

const videoLabel = /(?:\bofficial\s+(?:music\s+)?video\b|\bmusic\s+video\b|\bofficial\s+mv\b|\[\s*mv\s*\]|\(\s*mv\s*\)|(?<![\p{L}\p{N}])(?:видео)?клип(?![\p{L}\p{N}])|премьера\s+(?:видео)?клипа)/iu
const shorts = /(?:^|\s)#shorts?\b/iu
const channelTail = /\s*(?:vevo|official|music|tv|channel)$/u

/** Канал исполнителя по имени (без значка подтверждения — его API не отдаёт): только для порядка и улики «клип». */
function ownChannel(channel: string, rec: ClipRecording) {
  const ch = normalizeName(channel).replace(/\s+/g, ' ').replace(channelTail, '').replace(/\s/g, '')
  if (!ch) return false
  return [rec.artist, ...(rec.artists ?? [])].some(a => normalizeName(a).replace(/\s/g, '') === ch)
}

export function toCandidate(item: ServerClip, rec: ClipRecording): ClipCandidate {
  const own = ownChannel(item.channel, rec)
  const kind: ClipCandidate['kind'] =
    item.duration_s <= 60 || shorts.test(item.title) ? 'short' :
    / - topic$/iu.test(item.channel.trim()) ? 'static-audio' :
    item.source === 'youtube-music' || videoLabel.test(item.title) || (own && item.category === '10') ? 'music-video' : 'unknown'
  return { id: item.id, title: item.title, channel: item.channel, artists: item.artists, source: item.source, kind, embeddable: item.embeddable,
    syndicated: item.syndicated, channelRole: own ? 'verified-artist' : 'other', durationSec: item.duration_s }
}
