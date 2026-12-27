import { isShareService, validId } from '../share-link'

/** Тот же текстовый формат у iPhone. Только публичный ref и два значения в миллисекундах. */
export interface TrackMoment { ref: string; at: number; duration: number }

export function validMoment(m: TrackMoment) {
  const [service, id, ...rest] = m.ref.split(':')
  return !rest.length && isShareService(service) && validId(service, id)
    && Number.isSafeInteger(m.at) && Number.isSafeInteger(m.duration)
    && m.at > 0 && m.at < m.duration && m.duration <= 2_147_483_647
}

export function momentLink(m: TrackMoment) {
  if (!validMoment(m)) return null
  return 'sonar://track/' + m.ref + '?at=' + m.at + '&duration=' + m.duration
}

export function messageMoments(text: string): TrackMoment[] {
  const result = new Map<string, TrackMoment>()
  for (const token of text.split(/\s+/)) {
    const hit = /^sonar:\/\/track\/([a-z]{2}:[a-zA-Z0-9_-]+)\?at=([1-9]\d{0,9})&duration=([1-9]\d{0,9})$/.exec(token)
    if (!hit) continue
    const m = { ref:hit[1], at:Number(hit[2]), duration:Number(hit[3]) }
    if (validMoment(m)) result.set(token, m)
  }
  return [...result.values()]
}

export function matchesMoment(m: TrackMoment, ref: string, duration: number, alternate: boolean) {
  return validMoment(m) && ref === m.ref && !alternate && Number.isFinite(duration)
    && m.at < duration && Math.abs(duration - m.duration) <= 1000
}

export function momentTime(at: number) {
  return Math.floor(at / 60000) + ':' + String(Math.floor(at / 1000) % 60).padStart(2, '0')
}

export function momentBody(text: string, moments: TrackMoment[]): string {
  if (!moments.length) return text
  const links = new Set(moments.map(momentLink))
  return text.split(/(\s+)/).filter(part => !links.has(part)).join('').trim()
}
