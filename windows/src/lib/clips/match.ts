// §3: pure identity/eligibility only. No provider calls, playback, filesystem or IPC here.
import { validId } from '../share-link'
import { normalizeName } from '../unified-search'

export interface ClipRecording {
  title: string
  artist: string
  /** Pass provider credits (or the known reupload artist), never the uploader/channel. */
  artists?: readonly string[]
  durationMs?: number
}
export interface ClipCandidate {
  id: string
  title: string
  channel: string
  /** Explicit recording credits, not the free-text channel name. */
  artists?: readonly string[]
  /** Evidence provided by the caller. A music search result / category alone is not a music video. */
  kind: 'music-video' | 'unknown' | 'short' | 'static-audio'
  /** Guest catalog identifies official videos. Only the player can check whether they embed. */
  source?: 'youtube-music'
  embeddable?: boolean
  syndicated?: boolean
  channelRole?: 'verified-artist' | 'verified-label' | 'other'
  durationSec?: number
}
export interface ClipScore {
  candidate: ClipCandidate
  score: number // 0..100; not a probability.
  title: number
  participants: number
  primary: boolean
  eligible: boolean
  reason: 'ready' | 'unavailable' | 'variant' | 'different-recording' | 'unconfirmed' | 'duration'
}
const fold = (s: string) => s.slice(0, 512).normalize('NFKC').replace(/[‐‑‒–—―−]/gu, '-')
const norm = (s: string) => normalizeName(fold(s)).replace(/\s+/g, ' ')
const videoLabel = /(?:\bofficial\s+(?:music\s+)?video\b|\bmusic\s+video\b|официальный\s+(?:видео)?клип|премьера\s+(?:видео)?клипа)/giu
const versions: readonly [string, RegExp][] = [
  ['cover', /^(?:.*\s)?(?:cover(?:\s+by\b.*)?|кавер(?:\s+версия)?)$/iu],
  ['live', /^(?:live(?:\s+(?:at|from|in|session|version|performance|concert)\b.*)?|concert(?:\s+version)?|лайв|концертная версия)$/iu],
  ['remix', /^(?:.*\s)?(?:remix|ремикс)(?:\s+version)?$/iu],
  ['sped', /^(?:sped\s*up|nightcore|ускоренная версия)(?:\s+(?:version|edit))?$/iu],
  ['slowed', /^(?:slowed(?:\s*(?:\+|&|and)\s*reverb)?|замедленная версия)(?:\s+version)?$/iu],
  ['karaoke', /^(?:karaoke|караоке)(?:\s+version)?$/iu],
  ['lyrics', /^(?:official\s+)?(?:lyrics?(?:\s+video)?|текст(?:\s+песни)?|лирик видео)$/iu],
  ['visualizer', /^(?:official\s+)?(?:visuali[sz]er|визуализатор)$/iu],
  ['fan', /^(?:fan[\s-]*(?:made|edit|video)(?:\s+video)?|фанатский\s+(?:монтаж|клип))$/iu],
  ['audio', /^(?:official\s+audio|audio\s+only|static\s+audio|официальное аудио)$/iu],
  ['shorts', /^#?shorts?$/iu],
]
const suffix = /(?:^|\s+)(official\s+(?:audio|lyric[s]?(?:\s+video)?|visuali[sz]er)|lyrics\s+video|lyric\s+video|fan[\s-]*(?:edit|video)|sped\s*up|slowed(?:\s*(?:\+|&)\s*reverb)?|#shorts)\s*$/iu
function versionOf(s: string) {
  const kind = versions.find(([, re]) => re.test(s.trim()))?.[0]
  // Two remixes of one song are not interchangeable. Preserve venue/remixer/cover attribution.
  return kind && ['remix', 'cover', 'live'].includes(kind) ? kind + ':' + norm(s) : kind
}
const feature = /(?:\s|^)(?:feat(?:uring)?|ft)\.?\s+(.+)$/iu

function credits(parts: readonly string[], known: readonly string[] = []) {
  const values = new Set<string>()
  for (const raw of parts.slice(0, 32)) {
    const whole = norm(raw)
    if (known.includes(whole)) { values.add(whole); continue }
    for (const part of fold(raw).split(/\s*[,;]\s*|\s+(?:ft\.?|feat\.?|featuring|×|x)\s+/iu)) {
      const key = norm(part)
      if (!key) continue
      // An ampersand can be part of a band's name. Split only if separate credits corroborate every part.
      const amp = part.split(/\s+&\s+/u).map(norm)
      if (amp.length > 1 && !known.includes(key) && amp.every(k => known.includes(k))) amp.forEach(k => values.add(k))
      else values.add(key)
    }
  }
  return [...values]
}

function parseTitle(raw: string, literal = '') {
  const people: string[] = [], variants = new Set<string>()
  function annotation(raw: string): string {
    const text = raw.trim()
    const ft = feature.exec(text)
    if (ft && ft.index === 0) { people.push(ft[1]); return '' }
    const version = versionOf(text)
    if (version) { variants.add(version); return '' }
    // Preserve unrecognised parentheticals. They may distinguish two compositions.
    return text.replace(videoLabel, '').trim()
  }
  let title = fold(raw).replace(/\(([^()]*)\)|\[([^\[\]]*)\]/gu, (_, a, b) => ' ' + annotation(a ?? b) + ' ')
  const tokens = title.split(/\s+-\s+/u).map(part => {
    const ft = feature.exec(part)
    if (!ft) return part
    people.push(ft[1]); return part.slice(0, ft.index)
  })
  for (let i = tokens.length - 1; i > 0; i--) {
    if (literal && norm(tokens[i]) === literal) continue
    const v = versionOf(tokens[i])
    if (v) { variants.add(v); tokens.splice(i, 1) }
  }
  title = tokens.join(' - ').replace(suffix, (text, label: string) => {
    if (literal && norm(label) === literal) return text
    const v = versionOf(label)
    if (v) { variants.add(v); return ' ' }
    return text
  }).replace(videoLabel, ' ')
  return { title: title.trim(), people, variants }
}

function titleScore(a: string, b: string): number {
  if (!a || !b) return 0
  if (a === b) return 1
  if (Math.min(a.replaceAll(' ', '').length, b.replaceAll(' ', '').length) <= 5) return 0
  // Bounded Levenshtein on normalised code points. Never discard arbitrary words from the song title.
  const x = Array.from(a), y = Array.from(b)
  if (x.length > 180 || y.length > 180) return 0
  let prev = Array.from({ length: y.length + 1 }, (_, i) => i)
  for (let i = 0; i < x.length; i++) {
    const next = [i + 1]
    for (let j = 0; j < y.length; j++) next.push(Math.min(next[j] + 1, prev[j + 1] + 1, prev[j] + Number(x[i] !== y[j])))
    prev = next
  }
  return 1 - prev[y.length] / Math.max(x.length, y.length)
}

function recording(source: ClipRecording) {
  const parsed = parseTitle(source.title)
  const structured = [...new Set((source.artists ?? []).map(norm).filter(Boolean))]
  const artists = credits([...(structured.length ? source.artists! : [source.artist]), ...parsed.people], structured)
  const pieces = parsed.title.split(/\s+-\s+/u)
  // TITLE_SPLIT: only remove a delimited artist prefix when credits corroborate it.
  if (pieces.length > 1 && credits([pieces[0]], artists).every(k => artists.includes(k))) parsed.title = pieces.slice(1).join(' - ')
  return { title: norm(parsed.title), artists, primary: structured[0] ?? artists[0], variants: parsed.variants }
}

export function scoreClip(source: ClipRecording, candidate: ClipCandidate): ClipScore {
  const target = recording(source), parsed = parseTitle(candidate.title, target.title)
  const parts = parsed.title.split(/\s+-\s+/u)
  const possibilities = [{ title: parsed.title, artists: [] as string[] }]
  if (parts.length > 1) {
    // Match both «Artist — Song» and «Song — Artist», without splitting hyphenated artist names.
    possibilities.push({ title: parts.slice(1).join(' - '), artists: [parts[0]] },
      { title: parts.slice(0, -1).join(' - '), artists: [parts.at(-1)!] })
  }
  const rated = possibilities.map(p => {
    const artists = credits([...(candidate.artists ?? []), ...p.artists, ...parsed.people], target.artists)
    const title = titleScore(target.title, norm(p.title))
    const primary = !!target.primary && artists.includes(target.primary)
    const participants = target.artists.filter(a => artists.includes(a)).length / Math.max(1, target.artists.length, artists.length)
    return { title, participants, primary, score: 100 * (0.6 * title + 0.4 * participants) }
  }).sort((a, b) => b.score - a.score)
  const best = rated[0]
  const differentVersion = target.variants.size !== parsed.variants.size || [...target.variants].some(v => !parsed.variants.has(v))
  const length = source.durationMs && source.durationMs > 0 ? source.durationMs / 1000 : 0
  const sec = candidate.durationSec
  let reason: ClipScore['reason'] = 'ready'
  if (!validId('yt', candidate.id) || candidate.embeddable === false || candidate.syndicated === false) reason = 'unavailable'
  else if (differentVersion || candidate.kind === 'short' || candidate.kind === 'static-audio') reason = 'variant'
  else if (!best.primary || best.title < .8 || best.score < 80) reason = 'different-recording'
  else if (candidate.kind !== 'music-video') reason = 'unconfirmed'
  else if (candidate.source === 'youtube-music') {
    if (best.title !== 1 || best.participants !== 1 || !length || !sec) reason = 'unconfirmed'
    else if (Math.abs(sec - length) > Math.max(15, length * .15)) reason = 'duration'
  }
  else if (candidate.embeddable !== true || candidate.syndicated !== true) reason = 'unconfirmed'
  else if (length && sec && (sec < length * .65 || sec > length * 2 + 60)) reason = 'duration'
  return { candidate, ...best, eligible: reason === 'ready', reason }
}

export type ClipDecision =
  | { kind: 'auto'; match: ClipScore }
  | { kind: 'choose'; matches: ClipScore[] }
  | { kind: 'manual'; suggestions: ClipScore[] }

/** No label is a guarantee of playability; the player must handle refusal at launch. */
export function rankClips(source: ClipRecording, candidates: readonly ClipCandidate[], excluded: ReadonlySet<string> = new Set()): ClipDecision {
  const seen = new Set<string>()
  const ranked = candidates.slice(0, 50).filter(c => {
    if (!validId('yt', c.id) || excluded.has(c.id) || seen.has(c.id)) return false
    seen.add(c.id); return true
  }).map(c => scoreClip(source, c)).sort((a, b) => b.score - a.score ||
    Number(b.candidate.channelRole?.startsWith('verified-') === true) - Number(a.candidate.channelRole?.startsWith('verified-') === true) ||
    Math.abs((a.candidate.durationSec ?? Infinity) - (source.durationMs ?? 0) / 1000) -
    Math.abs((b.candidate.durationSec ?? Infinity) - (source.durationMs ?? 0) / 1000))
  const eligible = ranked.filter(c => c.eligible)
  if (!eligible.length) return { kind: 'manual', suggestions: ranked.filter(c => c.reason === 'unconfirmed' || c.reason === 'duration') }
  const near = eligible.filter(c => eligible[0].score - c.score < 5)
  return near.length > 1 ? { kind: 'choose', matches: near } : { kind: 'auto', match: eligible[0] }
}
