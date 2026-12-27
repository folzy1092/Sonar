<script lang="ts">
  import { onDestroy } from 'svelte'
  import Icon from './Icon.svelte'
  import { library } from '../lib/library.svelte'
  import { api, errorText } from '../lib/api'
  import { t } from '../lib/i18n.svelte'
  import { confirm } from '../lib/confirm.svelte'
  import { toast } from '../lib/toast.svelte'
  import { importScopeEpoch } from '../lib/import-scope'
  import { importStamp } from '../lib/save-mine.svelte'
  import { router } from '../app/router.svelte'

  let { source, disabled = false, save, primary = false }: {
    source: string; disabled?: boolean; save: () => Promise<void>; primary?: boolean
  } = $props()
  let busy = $state(false)
  let mounted = true
  onDestroy(() => { mounted = false })
  const copy = $derived(library.playlists.find(p => p.source_ref === source))
  const shared = $derived(copy && (copy.owner || copy.collaborators.length))

  async function toggle() {
    if (busy) return
    const list = copy
    if (list && shared) return router.go('playlist', list.id)
    const epoch = importScopeEpoch(), stamp = importStamp()
    const current = () => epoch === importScopeEpoch() && !!stamp && stamp === importStamp()
    busy = true
    try {
      if (!list) return await save()
      const ok = await confirm.ask({
        title: t('Убрать из моих плейлистов'), text: list.name,
        yes: t('Удалить'), no: t('Отмена'), danger: true,
      })
      if (!ok || !mounted || !current() || copy?.id !== list.id || shared || copy.updated_at !== list.updated_at) return
      await api.deletePlaylist(list.id)
      if (!current()) return
      await library.refreshPlaylists(current)
      if (current()) toast.show(t('Плейлист «{title}» удалён', { title: list.name }))
    } catch (error) {
      if (current()) toast.show(errorText(error))
    } finally {
      busy = false
    }
  }
</script>

<button class={primary ? 'btn primary press' : 'tool'} class:on={!!copy}
  disabled={busy || (!copy && disabled)} aria-busy={busy} aria-pressed={!!copy} onclick={toggle}>
  <Icon name={copy ? 'check' : 'addCircle'} size={16} />
  {shared ? t('Открыть') : copy ? t('Убрать из моих плейлистов') : t('В мои плейлисты')}
</button>
