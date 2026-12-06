// Любимые друга страницами («и ещё N», FIXES Э5в §1). Ответ страницы, который пришёл уже после смены профиля,
// в нового друга не дописывается: у каждого запроса своё «поколение», `reset()` его меняет.
import type { Track } from '../../lib/api'
import { publicTrack, type PublicTrack } from '../../lib/public-profile'

export interface LikesPage {
  tracks: PublicTrack[]
  next: number | null
}

export class LikesPager {
  extra = $state<Track[]>([])
  next = $state<number | null>(null)
  busy = $state(false)
  /** Сервер сказал, что дальше страниц нет (`next === null`): «и ещё N» прячется, даже если счётчик больше показанного
   *  (повторы отсеиваются, часть лайков могла пропасть с сервера). */
  done = $state(false)
  private gen = 0

  /** Другой профиль: список, курсор и «идёт загрузка» сбрасываются, ответы прошлых запросов теряют силу. */
  reset() {
    this.gen++
    this.extra = []
    this.next = null
    this.busy = false
    this.done = false
  }

  /** Дочитать страницу. `shown` — что уже на экране (для отсева повторов). Ошибку устаревшего запроса не отдаёт. */
  async more(username: string, shown: () => readonly Track[], fetchPage: (username: string, after: number) => Promise<LikesPage>) {
    if (this.busy) return
    const gen = this.gen
    this.busy = true
    try {
      const page = await fetchPage(username, this.next ?? shown().length)
      if (gen !== this.gen) return
      const seen = new Set(shown().map((x) => x.ref))
      this.extra = [...this.extra, ...page.tracks.map(publicTrack).filter((x) => !seen.has(x.ref))]
      this.next = page.next
      this.done = page.next === null
    } catch (e) {
      if (gen === this.gen) throw e
    } finally {
      if (gen === this.gen) this.busy = false
    }
  }
}
