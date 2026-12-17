import type { Lyrics, LyricsSnapshot } from './types'

const MEMORY_MAX = 100

/** Совмещает ответы команды с фоновыми снимками SQLite. В памяти только годный текст. */
export class LyricsLookup {
  private known = new Map<string, LyricsSnapshot>()
  private inflight = new Map<string, Promise<Lyrics | null>>()

  cached(ref: string): Lyrics | null {
    return this.known.get(ref)?.lyrics ?? null
  }

  accept(ref: string, snapshot: LyricsSnapshot): Lyrics | null {
    const current = this.known.get(ref)
    if (!snapshot.lyrics?.lines.some((line) => line.text.trim()) || (current && current.revision >= snapshot.revision)) {
      return current?.lyrics ?? null
    }
    this.known.delete(ref)
    this.known.set(ref, snapshot)
    if (this.known.size > MEMORY_MAX) this.known.delete(this.known.keys().next().value!)
    return snapshot.lyrics
  }

  get(ref: string, refresh: boolean, read: () => Promise<LyricsSnapshot>): Promise<Lyrics | null> {
    const previous = this.inflight.get(ref)
    if (!refresh && previous) return previous
    const saved = this.cached(ref)
    if (!refresh && saved) return Promise.resolve(saved)

    const request: Promise<Lyrics | null> = read()
      .then((snapshot) =>
        this.inflight.get(ref) === request ? this.accept(ref, snapshot) : this.cached(ref),
      )
      .finally(() => {
        if (this.inflight.get(ref) === request) this.inflight.delete(ref)
      })
    this.inflight.set(ref, request)
    return request
  }
}

/** Те же строки с новым таймингом не требуют повторного перевода или вычисления аннотаций. */
export function sameTexts(a: Lyrics | null, b: Lyrics | null): boolean {
  return a === b || (!!a && !!b && a.lines.length === b.lines.length &&
    a.lines.every((line, i) => line.text === b.lines[i].text))
}
