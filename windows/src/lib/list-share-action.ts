// «Поделиться» плейлистом или альбомом (docs/PACK_2.md §7): снимок уходит на сервер, в буфер — ссылка `/p/<код>`.
// Без входа и в офлайне ссылку не сделать: код выдаёт только сервер, длинной ссылки у списка нет.
import { account } from './account.svelte'
import { offline } from './offline.svelte'
import { toast } from './toast.svelte'
import { t, lang } from './i18n.svelte'
import { listShareUrl, type ListShareBody } from './list-share'
import { sharedLive } from './list-share-live.svelte'
import { confirm, type ConfirmAsk } from './confirm.svelte'
import { importScopeEpoch, libraryStamp, onImportScopeChange } from './import-scope'
import { playlistIdOfSource } from './list-share-live'

async function askScoped(q: ConfirmAsk) {
  const answer = confirm.ask(q)
  const id = confirm.current?.id
  const stop = onImportScopeChange(() => {
    if (confirm.current?.id === id) confirm.answer(false)
  })
  try { return await answer } finally { stop() }
}

async function review(body: ListShareBody | null, source: string | undefined, stamp: string, current: () => boolean) {
  const id = playlistIdOfSource(source)
  const code = source && id ? await account.lookupListLink(source, stamp).catch(() => null) : null
  if (!current()) return false
  let revoke = !body
  if (body) {
    const author = account.user?.username ?? ''
    const lines = body.tracks.slice(0, 3).map(t => [t.title, t.artist].filter(Boolean).join(' — '))
    if (body.tracks.length > lines.length) lines.push('+' + (body.tracks.length - lines.length))
    const publish = await askScoped({
      title: t('Публичная карточка'),
      text: t('По ссылке будут видны название, автор и треки.') + (id ? ' ' + t('Состав будет обновляться вместе с плейлистом.') : ''),
      preview: {
        title: [body.name, author ? '@' + author : ''].filter(Boolean).join(' · '), lines,
        revoke: code ? { label: t('Отозвать ссылку'), choose: () => { revoke = true; confirm.answer(false) } } : undefined,
      },
      yes: t('Скопировать ссылку'), no: t('Отмена'),
    })
    if (!current()) return false
    if (publish) return true
  }
  if (!revoke) return false
  if (!code || !id) {
    toast.show(t('Нечем делиться: в списке нет треков из сервисов'))
    return false
  }
  const sure = await askScoped({ title: t('Отозвать ссылку?'), text: t('По старой ссылке плейлист больше не откроется.'),
    yes: t('Отозвать ссылку'), no: t('Отмена'), danger: true })
  if (sure && current()) {
    const ok = await account.revokeListLink(code, stamp).catch(() => false)
    if (current()) {
      if (ok) sharedLive.forget(id)
      toast.show(ok ? t('Ссылка отозвана') : t('Не удалось отозвать ссылку'))
    }
  }
  return false
}

/** Запрос ссылки ждёт ответа сервера до 15 с (`TIMEOUT` в account.rs): тост «Готовим ссылку…» держим дольше. */
const PREPARING_TOAST_MS = 20_000
/** Уже идёт запрос — повторное нажатие его не дублирует (второй запрос и два тоста «скопирована»). */
let sharing = false

export async function shareList(body: ListShareBody | null, emptySource?: string) {
  if (!body && !emptySource) {
    toast.show(t('Нечем делиться: в списке нет треков из сервисов'))
    return
  }
  if (offline.on) {
    toast.show(t('В офлайне ссылку не сделать'))
    return
  }
  if (!account.signedIn) {
    toast.show(t('Войди в аккаунт Sonar, чтобы делиться плейлистами'))
    return
  }
  if (sharing) return
  sharing = true
  try {
    const epoch = importScopeEpoch()
    const stamp = libraryStamp()
    const current = () => importScopeEpoch() === epoch && stamp === libraryStamp() && account.signedIn && !offline.on
    if (!stamp) return toast.show(t('Сессия сменилась — повтори'))
    const confirmed = await review(body, body?.source ?? emptySource, stamp, current)
    if (!body || !confirmed || !current()) return
    toast.show(t('Готовим ссылку…'), PREPARING_TOAST_MS)
    let code: string
    try {
      code = await account.shareCode({ ...body, publish: true }, stamp)
      if (!current()) return
    } catch (e) {
      if (!current()) return
      const why = e instanceof Error ? e.message : String(e)
      toast.show(why === 'signed_out' ? t('Войди в аккаунт Sonar, чтобы делиться плейлистами') : t('Не получилось сделать ссылку: {error}', { error: why }))
      return
    }
    sharedLive.remember(body.source)
    try {
      await navigator.clipboard.writeText(listShareUrl(code, lang()))
      toast.show(body.kind === 'album' ? t('Ссылка на альбом скопирована') : t('Ссылка на плейлист скопирована'))
    } catch {
      toast.show(t('Не получилось скопировать'))
    }
  } finally {
    sharing = false
  }
}
