import type { Track } from '../../lib/api'
import { sessionEnded } from '../../lib/account-ban'
import { publicTrack, type PublicTrack } from '../../lib/public-profile'

interface LikesPage {
  count: number
  tracks: PublicTrack[]
  next: number | null
}

type ReadPage = (after: number) => Promise<LikesPage>

function hidesLikes(error: unknown): boolean {
  // account_api передаёт текст сервера для 404, а не его JSON-код.
  const text = error instanceof Error ? error.message : String(error)
  return sessionEnded(error) || ['not_found', 'Раздел закрыт', 'Такого профиля нет'].includes(text)
}

/** Страницы принадлежат конкретному просмотру, а не аккаунту друга или локальной медиатеке. */
export class FriendLikesList {
  tracks = $state<Track[]>([])
  count = $state(0)
  next = $state<number | null>(0)
  status = $state<'loading' | 'ready' | 'missing' | 'error'>('loading')
  busy = $state(false)
  failed = $state(false)
  private revision = 0

  reset() {
    this.invalidate()
    this.tracks = []
    this.count = 0
    this.next = 0
    this.status = 'loading'
    this.busy = false
    this.failed = false
  }

  invalidate() {
    this.revision++
  }

  /** Загружает порцию или всю коллекцию для кнопок очереди. Закрытый раздел очищается даже на второй странице. */
  async read(readPage: ReadPage, current: () => boolean, all = false): Promise<boolean> {
    if (!current() || this.busy) return false
    if (this.next === null) return this.status === 'ready'
    this.busy = true
    this.failed = false
    const revision = this.revision
    const live = () => revision === this.revision && current()
    // Снимок размера: пока идут запросы, новые лайки владельца не превращают его в бесконечную догрузку.
    let ceiling = this.count || null
    while (this.next !== null && live()) {
      try {
        const after: number = this.next
        const page = await readPage(after)
        if (!live()) return false
        if (!Number.isSafeInteger(page.count) || page.count < 0 ||
            (page.next !== null && (!Number.isSafeInteger(page.next) || page.next <= after || page.next >= page.count))) {
          throw new Error('invalid likes page')
        }
        ceiling ??= page.count
        const seen = new Set(this.tracks.map((track) => track.ref))
        const fresh = page.tracks.map(publicTrack).filter((track) => {
          if (seen.has(track.ref)) return false
          seen.add(track.ref)
          return true
        })
        this.tracks = [...this.tracks, ...fresh]
        this.count = page.count
        this.next = page.next
        this.status = 'ready'
        if (!all || (page.next !== null && page.next >= ceiling)) break
      } catch (error) {
        if (!live()) return false
        if (hidesLikes(error)) {
          this.tracks = []
          this.count = 0
          this.next = null
          this.status = 'missing'
        } else if (this.status === 'ready') this.failed = true
        else this.status = 'error'
        this.busy = false
        return false
      }
    }
    if (!live()) return false
    this.busy = false
    return this.status === 'ready'
  }
}
