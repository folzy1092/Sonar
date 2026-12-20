// Видимый плеер YouTube без чужого скрипта в окне Sonar: iframe youtube-nocookie и протокол postMessage IFrame API
// (то же, что делает `iframe_api`, но без загрузки удалённого JS в окно с доступом к Tauri IPC). Только разбор и адреса.
import { validId } from '../share-link'

export const YT_ORIGIN = 'https://www.youtube-nocookie.com'

/** Адрес встройки — только для проверенного 11-значного ID; своих параметров извне не принимаем. */
export function embedUrl(id: string, origin: string, startSec = 0): string | undefined {
  if (!validId('yt', id)) return
  const q = new URLSearchParams({ enablejsapi: '1', autoplay: '0', rel: '0', playsinline: '1', iv_load_policy: '3' })
  if (/^https?:\/\/[\w.-]+(?::\d+)?$/u.test(origin)) {
    q.set('origin', origin)
    q.set('widget_referrer', origin)
  }
  const start = Math.floor(startSec)
  if (start > 0 && start < 6 * 3600) q.set('start', String(start))
  return `${YT_ORIGIN}/embed/${id}?${q}`
}

export type YtEvent =
  | { type: 'ready' }
  | { type: 'blocked' }
  | { type: 'state'; state: number }
  | { type: 'error'; code: number }
  | { type: 'time'; sec: number }
  | { type: 'duration'; sec: number }
  | { type: 'buffered'; fraction: number }

/** Сообщение iframe → события. Чужие форматы и мусор — пустой список. */
export function parseYtMessage(data: unknown): YtEvent[] {
  let msg: unknown = data
  if (typeof data === 'string') {
    if (data.length > 64 * 1024) return []
    try { msg = JSON.parse(data) } catch { return [] }
  }
  if (!msg || typeof msg !== 'object') return []
  const { event, info } = msg as { event?: unknown; info?: unknown }
  const num = (v: unknown) => (typeof v === 'number' && Number.isFinite(v) ? v : undefined)
  switch (event) {
    case 'onAutoplayBlocked': return [{ type: 'blocked' }]
    case 'onReady': return [{ type: 'ready' }]
    case 'onStateChange': { const s = num(info); return s === undefined ? [] : [{ type: 'state', state: s }] }
    case 'onError': { const c = num(info); return c === undefined ? [] : [{ type: 'error', code: c }] }
    case 'infoDelivery':
    case 'initialDelivery': {
      if (!info || typeof info !== 'object') return []
      const out: YtEvent[] = []
      const s = num((info as { playerState?: unknown }).playerState)
      const t = num((info as { currentTime?: unknown }).currentTime)
      const d = num((info as { duration?: unknown }).duration)
      // из сводок берём только конец видео: «играет» оттуда может прийти с опозданием, уже после нашей паузы,
      // и снова забрал бы звук у Sonar; переходы «играет/пауза» приходят событием onStateChange
      const b = num((info as { videoLoadedFraction?: unknown }).videoLoadedFraction)
      if (b !== undefined && b >= 0 && b <= 1) out.push({ type: 'buffered', fraction: b })
      if (s === 0) out.push({ type: 'state', state: s })
      if (t !== undefined && t >= 0) out.push({ type: 'time', sec: t })
      if (d !== undefined && d > 0) out.push({ type: 'duration', sec: d })
      return out
    }
    default: return []
  }
}

export const listeningMessage = (id: number) => JSON.stringify({ event: 'listening', id, channel: 'widget' })
export type YtCommand = 'playVideo' | 'pauseVideo' | 'stopVideo' | 'seekTo' | 'setVolume' | 'addEventListener'
export const commandMessage = (id: number, func: YtCommand, args: unknown[] = []) =>
  JSON.stringify({ event: 'command', func, args, id, channel: 'widget' })

/** Состояния плеера IFrame API. */
export const YT_ENDED = 0, YT_PLAYING = 1, YT_PAUSED = 2, YT_BUFFERING = 3

export type ClipFailure = 'bad_request' | 'player' | 'unavailable' | 'not_embeddable' | 'identity' | 'timeout'

/** Коды `onError` IFrame API: 2, 5, 100, 101, 150, 152, 153. Незнакомый — сбой плеера. */
export function ytFailure(code: number): ClipFailure {
  switch (code) {
    case 2: return 'bad_request'
    case 100: return 'unavailable'
    case 101: case 150: case 152: return 'not_embeddable'
    case 153: return 'identity'
    default: return 'player'
  }
}

/** Видео самому недоступно (не сбой сети или плеера): такое не предлагаем снова сутки (`memory.ts` `unavailable`). */
export const lastingFailure = (f: ClipFailure) => f === 'unavailable' || f === 'not_embeddable'
