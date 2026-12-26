// Состав общей очереди после выхода. Личный журнал, владельцы строк и отметки времени не нужны.
import { account } from '../account.svelte'
import { api, type Track } from '../api'
import { importScopeEpoch, onImportScopeChange } from '../import-scope'
import { offline } from '../offline.svelte'
import { privateSession } from '../private-session.svelte'
import { settings } from '../settings.svelte'
import type { Room } from './room-core'
import { shareableTrack } from './room-seed'

type Song = Pick<Track, 'ref' | 'title' | 'artist'>
type Selection = { tracks: readonly Song[]; changed: boolean }
type Scope = { session: number; epoch: number; token: string; username: string; privacy: number }

function access(): Scope | null {
  const privacy = privateSession.mark()
  if (privacy === null || account.signedIn !== true || account.checked !== true || account.reachable !== true ||
      offline.on !== false || settings.loaded !== true || settings.loadFailed !== false || !account.user?.username) return null
  const token = settings.verifiedProfileStamp()
  const visible = (value: string) => value === 'everyone' || value === 'friends'
  if (!token || !visible(settings.get('privacy.room_visible')) || !visible(settings.get('privacy.now_playing'))) return null
  return { session: account.sessionGeneration, epoch: importScopeEpoch(), token, username: account.user.username, privacy }
}

function eligible(track?: Track): track is Track {
  return track?.available === true && !!track.title?.trim() && !!shareableTrack(track)
}

const song = ({ ref, title, artist }: Track): Song => ({ ref, title, artist })

class RoomSelection {
  private scope = $state.raw<Scope | null>(null)
  private preview = $state.raw<Selection | null>(null)
  private writing = $state.raw<Selection | null>(null)
  private roomId: string | null = null

  get allowed(): boolean {
    if (!this.scope) return true
    const owner = access()
    // Переключение туда и обратно между двумя ответами не возвращает старое разрешение.
    return owner?.session === this.scope.session && owner.epoch === this.scope.epoch &&
      privateSession.publicSince(this.scope.privacy) &&
      owner.token === this.scope.token && owner.username === this.scope.username
  }

  get current() { return this.allowed ? this.preview : null }
  get saving() { return this.writing !== null }

  clear() {
    this.scope = null
    this.roomId = null
    this.preview = null
    this.writing = null
  }

  enter(id: string) {
    this.clear()
    this.scope = access()
    if (this.scope) this.roomId = id
  }

  finish(before: Room | null, final: Room, cards: ReadonlyMap<string, Track>, requested: boolean) {
    const me = this.scope?.username
    if (!this.allowed || !me || !before || before.closed || before.id !== this.roomId || before.id !== final.id ||
        before.rev >= final.rev || !before.members.some(m => m.username === me)) return this.clear()
    const retained = final.members.some(m => m.username === me)
    // При исключении или отказе доступа список не открываем.
    if (retained ? !final.closed : !requested) return this.clear()
    const seen = new Map(before.queue.filter(q => q.entry_id).map(q => [q.entry_id, q.ref]))
    const saved = new Map<string, Song>()
    for (const { ref, entry_id } of final.queue) {
      if (!entry_id || seen.get(entry_id) !== ref || saved.has(ref)) continue
      const track = cards.get(ref)
      if (track?.ref === ref && eligible(track)) saved.set(ref, song(track))
    }
    if (!saved.size) return this.clear()
    this.roomId = null
    this.preview = { tracks: [...saved.values()], changed: false }
  }

  dismiss(selection: Selection) {
    if (this.preview === selection && !this.saving) this.clear()
  }

  async save(selection: Selection, name: string, saveToMine: typeof import('../save-mine.svelte').saveToMine) {
    if (!this.scope || this.saving || this.current !== selection) return
    const scopeToken = this.scope.token
    this.writing = selection
    try {
      // Новый доступ к сети не нужен. Берём актуальные карточки из кэша своего аккаунта.
      const rows = new Map<string, Track>()
      for (let i = 0; i < selection.tracks.length; i += 100) {
        const batch = selection.tracks.slice(i, i + 100).map(t => t.ref)
        const result = await api.cachedTracks(batch).catch(() => null)
        if (this.current !== selection) return
        if (!result) return this.clear()
        for (const track of result) if (eligible(track)) rows.set(track.ref, track)
      }
      const tracks = selection.tracks.map(t => rows.get(t.ref)).filter(eligible)
      if (!tracks.length) return this.clear()
      if (tracks.length !== selection.tracks.length ||
          tracks.some((t, i) => t.title !== selection.tracks[i].title || t.artist !== selection.tracks[i].artist)) {
        this.preview = { tracks: tracks.map(song), changed: true }
        return
      }
      // В новой личной копии нет ссылок на комнату и её участников.
      const saved = await saveToMine({ name, scopeToken, tracks })
      if (saved && this.current === selection) this.clear()
    } finally {
      if (this.writing === selection) this.writing = null
    }
  }
}

export const roomSelection = new RoomSelection()
onImportScopeChange(() => roomSelection.clear())
