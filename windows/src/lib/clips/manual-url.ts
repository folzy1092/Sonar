import { validId } from '../share-link'

const HOSTS = new Set(['youtube.com', 'www.youtube.com', 'm.youtube.com', 'music.youtube.com', 'youtu.be'])

/** A public video id only; neither the original URL nor its tracking parameters cross the IPC/iframe boundary. */
export function manualVideoId(raw: string): string | undefined {
  const value = raw.trim()
  // Check literal authority/path before WHATWG URL can normalize alternate hosts, ports or path segments.
  const match = /^(https:\/\/)?([^/?#]+)(\/[^?#]*)(?:[?#].*)?$/iu.exec(value)
  if (!match || /[\s\u0000-\u001f\u007f\\]/u.test(value)) return
  const [, scheme, authority, path] = match
  const host = authority.toLowerCase()
  if (!HOSTS.has(host)) return
  if (host === 'youtu.be' || path.startsWith('/shorts/')) {
    const id = (host === 'youtu.be' ? /^\/([\w-]{11})\/?$/u : /^\/shorts\/([\w-]{11})\/?$/u).exec(path)?.[1]
    return validId('yt', id) ? id : undefined
  }
  if (path !== '/watch') return
  try {
    const ids = new URL(scheme ? value : `https://${value}`).searchParams.getAll('v')
    return ids.length === 1 && validId('yt', ids[0]) ? ids[0] : undefined
  } catch { return }
}
export const watchUrl = (id: string) => validId('yt', id) ? 'https://www.youtube.com/watch?v=' + id : undefined
