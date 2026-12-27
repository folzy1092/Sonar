<script lang="ts" module>
  import { SvelteSet } from 'svelte/reactivity'
  // Multiple surfaces for one source share the same confirmation/write, not a global busy flag.
  const pending = new SvelteSet<string>()
</script>

<script lang="ts">
  import { onDestroy } from 'svelte'
  import Icon from './Icon.svelte'
  import { library } from '../lib/library.svelte'
  import { api, errorText } from '../lib/api'
  import { t } from '../lib/i18n.svelte'
  import { confirm } from '../lib/confirm.svelte'
  import { toast } from '../lib/toast.svelte'
  import { importScopeEpoch, onImportScopeChange } from '../lib/import-scope'
  import { importStamp } from '../lib/save-mine.svelte'
  import { receiptText } from '../lib/playlist-receipt'
  import { router } from '../app/router.svelte'

  let { source, disabled = false, save, primary = false }: {
    source: string; disabled?: boolean; save: () => Promise<void>; primary?: boolean
  } = $props()
  let epoch = $state(importScopeEpoch())
  onDestroy(onImportScopeChange(() => { epoch = importScopeEpoch() }))
  const key = $derived(JSON.stringify([epoch, source]))
  const busy = $derived(pending.has(key))
  let mounted = true
  onDestroy(() => { mounted = false })
  const copy = $derived(library.playlists.find(p => p.source_ref === source))
  const shared = $derived(copy && (copy.owner || copy.collaborators.length))

  async function toggle() {
    if (busy) return
    const list = copy
    if (list && shared) return router.go('playlist', list.id)
    const capturedEpoch = importScopeEpoch(), stamp = importStamp(), work = key, expectedSource = source
    const current = () => capturedEpoch === importScopeEpoch() && !!stamp && stamp === importStamp()
    pending.add(work)
    try {
      if (!list) return await save()
      const ok = await confirm.ask({
        title: t('Убрать из моих плейлистов'), text: list.name,
        yes: t('Удалить'), no: t('Отмена'), danger: true,
      })
      if (!ok || !mounted || !current() || source !== expectedSource || copy?.id !== list.id || shared ||
          copy.updated_at !== list.updated_at || copy.revision !== list.revision) return
      await api.removeSavedPlaylist(list, expectedSource, stamp)
      if (!current()) return
      library.applyPlaylistReceipt({ removed: list.id }, current)
      const refreshed = await library.refreshPlaylists(current, false)
      if (current()) toast.show(receiptText(t('Плейлист «{title}» удалён', { title: list.name }), refreshed))
    } catch (error) {
      if (current()) toast.show(errorText(error))
    } finally {
      pending.delete(work)
    }
  }
</script>

<button class={primary ? 'btn primary press' : 'tool'} class:on={!!copy}
  disabled={busy || (!copy && disabled)} aria-busy={busy} aria-pressed={!!copy} onclick={toggle}>
  <Icon name={copy ? 'check' : 'addCircle'} size={16} />
  {shared ? t('Открыть') : copy ? t('Убрать из моих плейлистов') : t('В мои плейлисты')}
</button>
