<script lang="ts">
  import { clipChoices, rememberClip, readClipMemory } from '../lib/clips/memory'
  import { manualVideoId, watchUrl } from '../lib/clips/manual-url'
  import { t } from '../lib/i18n.svelte'
  import { api } from '../lib/api'
  import { offline } from '../lib/offline.svelte'
  let { trackRef }: { trackRef: string } = $props()
  const key = 'sonar.clip.watch-links.v1'
  function load() { try { return readClipMemory(JSON.parse(localStorage.getItem(key) ?? 'null')) } catch { return readClipMemory(null) } }
  let raw = $state(''), memory = $state(load()), error = $state(false)
  const saved = $derived(clipChoices(memory, trackRef).selected)
  const id = $derived(raw.trim() ? manualVideoId(raw) : saved)
  function save() { try { localStorage.setItem(key, JSON.stringify(memory)) } catch { /* session only */ } }
  async function open() {
    const selected = id, ref = trackRef, url = selected && watchUrl(selected)
    if (!selected || !url || offline.on) return
    error = false
    try {
      await api.openUrl(url)
      memory = rememberClip(load(), ref, selected, 'choose'); save()
    } catch { if (trackRef === ref) error = true }
  }
</script>

<label>YouTube<input type="url" aria-label="YouTube URL" placeholder="https://youtu.be/…" bind:value={raw} oninput={() => error = false}/></label>
<div>
  <button type="button" disabled={!id || offline.on} onclick={open}>{t('Открыть на YouTube')}</button>
  {#if saved}<button type="button" onclick={() => { memory = rememberClip(load(), trackRef, saved!, 'reject'); save(); raw = '' }}>{t('Забыть ссылку')}</button>{/if}
</div>
{#if raw.trim() && !id}<small role="status">{t('Нужна ссылка на видео YouTube')}</small>{/if}
{#if error}<small role="status">{t('Не удалось открыть ссылку')}</small>{/if}

<style>
  label { display:grid; gap:.3rem; } input { min-width:0; width:100%; box-sizing:border-box; font:inherit; }
  div { display:flex; flex-wrap:wrap; gap:.5rem; } button { font:inherit; }
</style>
