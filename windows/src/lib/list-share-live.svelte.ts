// Живая ссылка плейлиста Sonar — рабочая часть (правила и чистые куски — `list-share-live.ts`): запоминает, какие
// плейлисты расшарены, и после правки через ~3 с тишины молча шлёт свежий снимок. Без тостов и без буфера обмена;
// офлайн или без входа — пропуск, ошибка — в журнал (`console.warn`), не в интерфейс.
import { api, onPlaylistEdited } from './api'
import { account } from './account.svelte'
import { offline } from './offline.svelte'
import { listShareBody } from './list-share'
import { keyedDebounce, playlistIdOfSource, readShared, writeShared } from './list-share-live'

class SharedLive {
  private ids = new Set<string>(readShared())
  private started = false
  private timer = keyedDebounce((id) => void this.resend(id))

  init() {
    if (this.started) return
    this.started = true
    onPlaylistEdited((id, gone) => {
      if (gone) this.forget(id)
      else if (this.ids.has(id)) this.timer.schedule(id)
    })
  }

  /** После успешного «Поделиться» (`source` тела — `pl:<id>`): дальше этот плейлист обновляет ссылку сам. */
  remember(source: string | undefined) {
    const id = playlistIdOfSource(source)
    if (!id || this.ids.has(id)) return
    this.ids.add(id)
    writeShared(this.ids)
  }

  forget(id: string) {
    this.timer.cancel(id)
    if (this.ids.delete(id)) writeShared(this.ids)
  }

  private async resend(id: string) {
    if (!this.ids.has(id) || offline.on || !account.signedIn) return
    try {
      const pl = await api.playlist(id)
      const body = listShareBody('playlist', pl.name, pl.tracks ?? [], { playlistId: pl.id })
      if (!body) return // в плейлисте не осталось треков сервисов — ссылку не затираем пустотой
      await account.shareCode({ ...body })
    } catch (e) {
      console.warn('живая ссылка плейлиста: снимок не отправился', e)
    }
  }
}

export const sharedLive = new SharedLive()
