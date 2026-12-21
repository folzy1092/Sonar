<script lang="ts">
  import { untrack } from 'svelte'
  import { api } from '../lib/api'
  import { loadClipMemory } from '../lib/clips/session.svelte'
  import { clipChoices } from '../lib/clips/memory'
  import { manualVideoId, watchUrl } from '../lib/clips/manual-url'
  import { windowsClipText } from '../lib/clips/windows-copy'
  import { offline } from '../lib/offline.svelte'
  import { t } from '../lib/i18n.svelte'

  let { trackRef }: { trackRef: string } = $props()
  const uid = $props.id()
  let raw = $state(untrack(() => watchUrl(clipChoices(loadClipMemory(), trackRef).selected ?? '') ?? ''))
  let error = $state(false)
  const url = $derived(watchUrl(manualVideoId(raw) ?? ''))

  function open(e: SubmitEvent) {
    e.preventDefault()
    if (!url || offline.on) return
    error = false
    void api.openUrl(url).catch(() => { error = true })
  }
</script>

<form class="link-form" onsubmit={open}>
  <label for={uid}>{windowsClipText('Ссылка на YouTube')}</label>
  <input id={uid} type="text" inputmode="url" autocomplete="off" autocapitalize="none" spellcheck="false"
    maxlength="2048" placeholder="youtube.com/watch?v=…" bind:value={raw} oninput={() => { error = false }} />
  <button type="submit" disabled={!url || offline.on}>{t('Открыть на YouTube')}</button>
  {#if raw.trim() && !url}<small role="status">{t('Нужна ссылка на видео YouTube')}</small>{/if}
  {#if offline.on}<small role="status">{t('Нет сети — YouTube недоступен')}</small>{/if}
  {#if error}<small role="status">{t('Не удалось открыть ссылку')}</small>{/if}
</form>

<style>
  .link-form { display: grid; gap: 8px; min-width: 0; }
  input, button { min-height: 34px; min-width: 0; padding: 4px 10px; border-radius: var(--radius-s); background: var(--hover); font: inherit; }
  input { user-select: text; }
  button { justify-self: start; }
  button:hover:not(:disabled) { background: var(--press); }
  button:disabled { opacity: .5; }
</style>
