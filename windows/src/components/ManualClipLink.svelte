<script lang="ts">
  // Ручная ссылка на клип YouTube: тот же видимый плеер режима «Клипы», что и автопоиск. Принимается только
  // 11-значный ID с youtube.com / youtu.be; сам введённый адрес никуда не уходит — ни в IPC, ни в iframe.
  import { clipChoices, rememberClip } from '../lib/clips/memory'
  import { manualVideoId, watchUrl } from '../lib/clips/manual-url'
  import { clips, loadClipMemory } from '../lib/clips/session.svelte'
  import { t } from '../lib/i18n.svelte'
  import { api } from '../lib/api'
  import { offline } from '../lib/offline.svelte'
  let { trackRef, onplay }: { trackRef: string; onplay?: () => void } = $props()
  let raw = $state(''), error = $state('')
  const saved = $derived.by(() => { void clips.memoryRevision; return clipChoices(loadClipMemory(), trackRef).selected })
  const id = $derived(raw.trim() ? manualVideoId(raw) : saved)
  function play() {
    const selected = id
    if (!selected || offline.on) return
    error = ''
    if (clips.ctl.playManual(trackRef, selected)) { raw = ''; onplay?.() }
    else error = t('Клип можно показать только для играющего трека')
  }
  async function open() {
    const selected = id, ref = trackRef, url = selected && watchUrl(selected)
    if (!selected || !url || offline.on) return
    error = ''
    try {
      await api.openUrl(url)
      clips.saveMemory(rememberClip(loadClipMemory(), ref, selected, 'choose'))
    } catch { if (trackRef === ref) error = t('Не удалось открыть ссылку') }
  }
</script>

<label>YouTube<input type="url" aria-label="YouTube URL" placeholder="https://youtu.be/…" bind:value={raw} oninput={() => error = ''}/></label>
<div>
  <button type="button" disabled={!id || offline.on} onclick={play}>{t('Смотреть в Sonar')}</button>
  <button type="button" disabled={!id || offline.on} onclick={open}>{t('Открыть на YouTube')}</button>
  {#if saved}<button type="button" onclick={() => { clips.saveMemory(rememberClip(loadClipMemory(), trackRef, saved!, 'reject')); raw = '' }}>{t('Забыть ссылку')}</button>{/if}
</div>
{#if raw.trim() && !id}<small role="status">{t('Нужна ссылка на видео YouTube')}</small>{/if}
{#if offline.on}<small role="status">{t('Нет сети — YouTube недоступен')}</small>{/if}
{#if error}<small role="status">{error}</small>{/if}

<style>
  label { display:grid; gap:.3rem; } input { min-width:0; width:100%; box-sizing:border-box; font:inherit; }
  div { display:flex; flex-wrap:wrap; gap:.5rem; } button { font:inherit; }
</style>
