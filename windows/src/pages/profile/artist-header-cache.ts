import type { Artist } from '../../lib/api'
import { profileArtistRef } from './artist-card'

export const HEADER_TEMPORARY = 'artist_header_temporary'
const OK_TTL = 5 * 60_000
const NO_TTL = 60_000
const LIMIT = 128
const PARALLEL = 3

interface Entry { promise: Promise<Artist | null>; expires: number }
type Read = (ref: string, cachedOnly: boolean, scope: string) => Promise<Artist | null>

/** Публичные карточки только по предоставленному подтверждённому ref. Ключ — сессия владельца+ref+тип чтения.
 * Отдельный отрицательный кэш, максимум три операции в полёте, повтор только временного отказа. */
export class ArtistHeaderCache {
  private entries = new Map<string, Entry>()
  private waiting: Array<() => void> = []
  private active = 0

  constructor(private read: Read, private now = Date.now, private pause = () => new Promise<void>(r => setTimeout(r, 400))) {}

  clear() { this.entries.clear() }

  get(owner: string, ref: string, scope: string, cachedOnly: boolean, current: () => boolean): Promise<Artist | null> {
    if (!current() || !owner || !scope || !profileArtistRef(ref) || (!cachedOnly && !ref.startsWith('sca:'))) return Promise.resolve(null)
    const key = JSON.stringify([owner, scope, ref, cachedOnly])
    const old = this.entries.get(key)
    if (old && old.expires > this.now()) return old.promise
    for (const [k, item] of this.entries) if (item.expires <= this.now()) this.entries.delete(k)
    if (this.entries.size >= LIMIT) {
      const oldest = [...this.entries].find(([, item]) => item.expires !== Infinity)
      if (!oldest) return Promise.resolve(null)
      this.entries.delete(oldest[0])
    }
    const entry: Entry = { promise: Promise.resolve(null), expires: Infinity }
    entry.promise = new Promise(resolve => {
      this.waiting.push(() => {
        void this.run(ref, scope, cachedOnly, current).catch(() => null).then(result => {
          entry.expires = this.now() + (result ? OK_TTL : NO_TTL)
          // Native online success also writes the header into the local catalog.
          // Replace an earlier negative local result, so immediate offline use sees it.
          if (result && !cachedOnly && current() && this.entries.get(key) === entry) {
            const local = JSON.stringify([owner, scope, ref, true])
            this.entries.set(local, { promise: Promise.resolve(result), expires: entry.expires })
          }
          resolve(result)
        }).finally(() => { this.active--; this.pump() })
      })
      // Queue starts after this entry has been published, even for an immediate/mock read.
      queueMicrotask(() => this.pump())
    })
    this.entries.set(key, entry)
    return entry.promise
  }

  private pump() {
    while (this.active < PARALLEL && this.waiting.length) {
      this.active++
      this.waiting.shift()?.()
    }
  }

  private async run(ref: string, scope: string, cachedOnly: boolean, current: () => boolean): Promise<Artist | null> {
    for (let attempt = 0; attempt < (cachedOnly ? 1 : 2); attempt++) {
      if (!current()) return null
      try {
        const card = await this.read(ref, cachedOnly, scope)
        return current() && card?.ref === ref ? card : null
      } catch (e) {
        const key = e instanceof Error ? e.message : e
        if (cachedOnly || attempt || key !== HEADER_TEMPORARY || !current()) return null
        await this.pause()
      }
    }
    return null
  }
}
