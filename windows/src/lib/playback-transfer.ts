// Плееры обмениваются только карточкой и позицией. Ни URL потока, ни каталог
// файлов, ни команда внешнего запуска не покидают устройство.
import type { Track, StreamUrl } from './api'

type Card = Pick<Track, 'ref' | 'title' | 'artist' | 'duration_ms' | 'explicit'>
export type Offer = {
  id: string
  phase: 'offered' | 'ready' | 'released' | 'playing' | 'expired' | 'cancelled'
  remaining_ms: number
  track: Card
  position_ms: number
}
export type Request = (body: Record<string, unknown>) => Promise<Offer>
type Result = 'playing' | 'cancelled' | 'incompatible' | 'failed'
const wait = (ms: number) => new Promise<void>(done => setTimeout(done, ms))
const now = () => performance.now()
const closed = (r: Offer) => r.phase === 'expired' || r.phase === 'cancelled'
export const transferable = (card: Card | null) => !!card && /^(sc|ym|sp|yt|ytm):[A-Za-z0-9_-]{1,160}$/.test(card.ref)
  && card.duration_ms > 0 && !!card.title.trim()
export function compatible(card: Card, track: Track, stream: StreamUrl) {
  return transferable(card) && track.available && track.ref === card.ref && track.explicit === card.explicit &&
    Math.abs(track.duration_ms - card.duration_ms) <= 1000 && !!stream.url && !stream.via && !stream.preview
}

async function bounded<T>(promise: Promise<T>, ms: number) {
  let timer: ReturnType<typeof setTimeout> | undefined
  try {
    return await Promise.race([promise, new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(Error('timeout')), Math.max(0, ms))
    })])
  } finally { clearTimeout(timer) }
}

type Session = {
  post: Request
  sameAccount: () => boolean
  valid: () => boolean
}
type Source = Session & {
  track: Track
  position: () => number
  pause: () => (() => void) | undefined
}

export async function sendPlayback(target: string, s: Source): Promise<Result> {
  if (!s.valid() || !transferable(s.track)) return 'incompatible'
  const {ref, title, artist, duration_ms, explicit} = s.track
  let resume: (() => void) | undefined
  let id = ''
  let released = false
  const call = (action: string, args = {}) => bounded(s.post({action, id, ...args}), 3500)
  try {
    const end = now() + 60_000
    let r = await call('offer', {target, track: {ref,title,artist,duration_ms,explicit}, position_ms:s.position()})
    id = r.id
    if (!id || r.track.ref !== ref) throw Error()
    while (now() < end && s.valid() && s.sameAccount() && r.phase === 'offered') {
      await wait(800)
      if (!s.sameAccount() || !s.valid()) break
      r = await call('status')
    }
    if (!s.sameAccount() || !s.valid() || r.phase !== 'ready' || r.id !== id || r.remaining_ms < 4000) throw Error()
    const position_ms = s.position()
    resume = s.pause()
    if (!resume) throw Error()
    released = true
    r = await call('release', {ref,position_ms})
    const deadline = now() + 16_000
    while (r.phase === 'released' && s.sameAccount() && now() < deadline) {
      await wait(800)
      if (!s.sameAccount()) return 'cancelled'
      r = await call('status')
    }
    if (r.phase === 'playing') return 'playing'
    if (!closed(r)) throw Error()
    if (s.sameAccount()) resume()
    return 'cancelled'
  } catch {
    if (!s.sameAccount()) return 'cancelled'
    if (!id) return 'failed'
    // При потере ответа на release выясняем, успел ли приёмник принять звук.
    // cancel и playing конкурируют в одной транзакции. Успех уже не отменяется.
    const deadline = now() + (released ? 17_000 : 0)
    do {
      try {
        const r = await call('cancel')
        if (r.phase === 'playing') return 'playing'
        if (closed(r)) {
          if (s.sameAccount()) resume?.()
          return 'cancelled'
        }
      } catch { /* нет ответа */ }
      if (!released) break
      await wait(800)
    } while (now() < deadline && s.sameAccount())
    return 'failed'
  }
}

type Receiver = Session & {
  prepare: (card: Card) => Promise<{track: Track; stream: StreamUrl}>
  start: (track: Track, stream: StreamUrl, position: number, live: () => boolean) => Promise<boolean>
  stop: () => void
}

export async function receivePlayback(offer: Offer, s: Receiver): Promise<Result> {
  const {id,track:card} = offer
  let started = false, accepted = false
  let deadline = now() + 15_000
  const live = () => s.sameAccount() && s.valid() && now() < deadline
  const call = (action: string, args = {}) => bounded(s.post({action,id,...args}), Math.min(3500,deadline-now()))
  try {
    if (offer.phase !== 'offered' || !live() || !transferable(card)) return 'incompatible'
    const {track,stream} = await bounded(s.prepare(card), 10_000)
    if (!live() || !compatible(card,track,stream)) return 'incompatible'
    let sent = now()
    let r = await call('ready',{ref: track.ref, duration_ms: track.duration_ms})
    deadline = sent + r.remaining_ms
    while (live() && r.phase === 'ready') {
      await wait(800)
      if (!live()) return 'cancelled'
      sent = now()
      r = await call('status')
    }
    deadline = sent + r.remaining_ms - 500
    if (!live() || r.phase !== 'released' || r.id !== id || r.track.ref !== card.ref ||
        deadline-now()<8500 || r.position_ms<0 || r.position_ms>=track.duration_ms) return 'cancelled'
    started = true
    if (!await bounded(s.start(track,stream,r.position_ms,live), 8000) || !live()) return 'failed'
    while (live()) {
      try {
        const reply = await call('playing')
        accepted = reply.phase === 'playing' && reply.id === id && s.sameAccount()
        return accepted ? 'playing' : 'cancelled'
      } catch {
        if (live()) await wait(300)
      }
    }
    return 'failed'
  } catch { return 'failed' }
  finally {
    if (!accepted) {
      deadline = 0
      if (started && s.sameAccount()) s.stop()
      if (s.sameAccount()) void s.post({action:'cancel',id}).catch(() => {})
    }
  }
}
