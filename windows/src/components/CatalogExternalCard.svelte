<script lang="ts">
  import EmptyState from './EmptyState.svelte'
  import Icon from './Icon.svelte'
  import '../pages/playlist-actions.css'
  import { api, errorText } from '../lib/api'
  import { offline } from '../lib/offline.svelte'
  import { toast } from '../lib/toast.svelte'
  import { t } from '../lib/i18n.svelte'
  import type { CatalogExternal } from '../lib/catalog-external'

  let { link }: { link: CatalogExternal } = $props()
  let opening = $state(false)
  const name = $derived(link.service === 'ВК Музыка' ? t('ВК Музыка') : link.service)
  async function open() {
    if (opening || offline.on) return
    opening = true
    try { await api.openUrl(link.url) } catch (e) { toast.show(errorText(e)) }
    finally { opening = false }
  }
</script>

{#if link.service !== 'Deezer'}
<EmptyState icon="link" title={name} text={link.service === 'Apple Music' ? t('Это отдельная песня. Для переноса списка нужна ссылка на альбом или плейлист.') : t('Импорт и воспроизведение из этого сервиса в Sonar пока недоступны.')} />
{/if}
<div class="external-action">
  <button class="btn playlist-btn press" onclick={open} disabled={opening || offline.on}>
    <Icon name="externalLink" size={16} /> {t('Открыть в {service}', { service: name })}
  </button>
</div>

<style>
  .external-action { display: flex; justify-content: center; margin: 0 0 1rem; }
</style>
