<script lang="ts">
  import Icon from './Icon.svelte'
  import type { DMMessage } from '../lib/dm/dm-core'
  import { t } from '../lib/i18n.svelte'

  // Keep the text/author intact. Only the application's generated track
  // fallback gets the shared vector icon, not emojis written by a person.
  let { message, prefix = '' }: { message: DMMessage | null; prefix?: string } = $props()
</script>

{#if !message}{t('Пока пусто')}
{:else if message.deleted}{t('Сообщение удалено')}
{:else}{prefix}{#if message.text.trim()}{message.text.trim()}
  {:else if message.attachments[0]?.kind === 'track'}<span class="track-icon"><Icon name="music" size={13} /></span> {t('Трек')}
  {:else}{t('Вложение')}{/if}
{/if}

<style>
  .track-icon { display: inline-flex; vertical-align: middle; }
</style>
