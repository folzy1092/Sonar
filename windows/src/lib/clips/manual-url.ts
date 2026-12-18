import { validId } from '../share-link'

/** Only return a canonical watch link to the public provider. Never send the input URL to native IPC. */
export function manualVideoId(raw: string): string | undefined {
  try {
    const u = new URL(raw.trim())
    if (u.protocol !== 'https:' || u.username || u.password || u.port) return
    const id = u.hostname === 'youtu.be' ? /^\/([\w-]{11})\/?$/.exec(u.pathname)?.[1] :
      ['youtube.com','www.youtube.com','m.youtube.com','music.youtube.com'].includes(u.hostname) &&
      u.pathname === '/watch' && u.searchParams.getAll('v').length === 1 ? u.searchParams.get('v') : null
    return validId('yt', id) ? id : undefined
  } catch { return }
}
export const watchUrl = (id: string) => validId('yt', id) ? 'https://www.youtube.com/watch?v=' + id : undefined
