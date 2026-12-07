// «Поделиться» плейлистом или альбомом (docs/PACK_2.md §7): снимок уходит на сервер, в буфер — ссылка `/p/<код>`.
// Без входа и в офлайне ссылку не сделать: код выдаёт только сервер, длинной ссылки у списка нет.
import { account } from './account.svelte'
import { offline } from './offline.svelte'
import { toast } from './toast.svelte'
import { t, lang } from './i18n.svelte'
import { listShareUrl, type ListShareBody } from './list-share'
import { sharedLive } from './list-share-live.svelte'

export async function shareList(body: ListShareBody | null) {
  if (!body) {
    toast.show(t('Нечем делиться — в списке нет треков из сервисов'))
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
  toast.show(t('Готовим ссылку…'), 5000)
  let code: string
  try {
    code = await account.shareCode({ ...body })
  } catch (e) {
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
}
