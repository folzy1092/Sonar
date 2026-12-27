// Живая ссылка плейлиста Sonar — рабочая часть (правила и чистые куски — `list-share-live.ts`): запоминает, какие
// плейлисты расшарены, и после правки через ~3 с тишины молча шлёт свежий снимок. Без тостов и без буфера обмена;
// офлайн или без входа — id ждёт следующего `sync-applied` и уходит тогда; ошибка — в журнал (`console.warn`).
// Правила общие с iPhone (`ListShareLive.swift`) — менять в обоих местах (перечень — в шапке `list-share-live.ts`).
import { importScopeEpoch, libraryStamp } from './import-scope'
import { api, onPlaylistEdited, onSyncApplied } from './api'
import { account } from './account.svelte'
import { offline } from './offline.svelte'
import { listShareBody } from './list-share'
import { keyedDebounce, playlistIdOfSource, readShared, ResendLedger, writeShared } from './list-share-live'

class SharedLive {
  private ids = new Set<string>(readShared())
  private ledger = new ResendLedger()
  private started = false
  private timer = keyedDebounce((id) => void this.resend(id))

  init() {
    if (this.started) return
    this.started = true
    onPlaylistEdited((id, gone) => {
      if (gone) this.forget(id)
      else if (this.ids.has(id)) this.timer.schedule(id)
    })
    // Синк применил изменения: после возврата сети и входа — досылаем пропущенное; с другого устройства — сверяем всё.
    onSyncApplied((count) => {
      const wanted = new Set(this.ledger.takePending())
      if (count > 0) for (const id of this.ids) wanted.add(id)
      for (const id of wanted) if (this.ids.has(id)) this.timer.schedule(id)
    })
    account.onSignedOut(() => this.clear())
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
    this.ledger.forget(id)
    if (this.ids.delete(id)) writeShared(this.ids)
  }

  /** Выход из аккаунта: набор расшаренных, ожидающие отправки и последние тела — всё очищается. */
  clear() {
    this.timer.cancelAll()
    this.ledger.clear()
    this.ids.clear()
    writeShared(this.ids)
  }

  private async resend(id: string) {
    if (!this.ids.has(id)) return
    if (offline.on || !account.signedIn) {
      this.ledger.defer(id)
      return
    }
    try {
      const epoch = importScopeEpoch()
      const stamp = libraryStamp()
      if (!stamp) return
      const pl = await api.playlist(id)
      if (!this.ids.has(id) || epoch !== importScopeEpoch() || stamp !== libraryStamp() || pl.id !== id) return
      const body = listShareBody('playlist', pl.name, pl.tracks ?? [], { playlistId: pl.id })
      if (!body) return // в плейлисте не осталось треков сервисов — ссылку не затираем пустотой
      if (this.ledger.isSame(id, body)) return
      await account.shareCode({ ...body, update: true }, stamp)
      if (epoch === importScopeEpoch() && this.ids.has(id)) this.ledger.sent(id, body) // вышли из аккаунта, пока шла отправка, — не запоминаем
    } catch (e) {
      console.warn('живая ссылка плейлиста: снимок не отправился', e)
    }
  }
}

export const sharedLive = new SharedLive()
