<script lang="ts">
  // A direct YouTube video link, not a title or a search URL. The same player handles results and pasted links.
  import { clips, loadClipMemory } from '../lib/clips/session.svelte'
  import { manualVideoId, watchUrl } from '../lib/clips/manual-url'
  import { clipChoices, rememberClip } from '../lib/clips/memory'
  import { offline } from '../lib/offline.svelte'
  import { t } from '../lib/i18n.svelte'
  import { windowsClipText } from '../lib/clips/windows-copy'
  let { trackRef, onplay }: { trackRef: string; onplay?: () => void } = $props()
  let raw = $state<string | null>(null), error = $state('')
  const saved = $derived.by(() => { void clips.memoryRevision; return clipChoices(loadClipMemory(), trackRef).selected })
  const input = $derived(raw ?? (saved ? watchUrl(saved) ?? '' : ''))
  const id = $derived(manualVideoId(input))
  function play(e: SubmitEvent) {
    e.preventDefault()
    if (!id || offline.on) return
    error = ''
    if (clips.ctl.playManual(trackRef, id)) { raw = null; onplay?.() }
    else error = t('Клип можно показать только для играющего трека')
  }
  function forget() {
    if (!saved) return
    if (clips.remotelyDisabled) return
    clips.saveMemory(rememberClip(loadClipMemory(), trackRef, saved, 'reject'))
    raw = ''
    error = ''
  }
</script>

<form onsubmit={play}>
  <label>{windowsClipText('Ссылка на YouTube')}
    <input type="text" inputmode="url" autocomplete="off" autocapitalize="none" spellcheck="false"
      maxlength="2048" placeholder="youtube.com/watch?v=…" value={input}
      oninput={e => { raw = e.currentTarget.value; error = '' }} />
  </label>
  {#if input.trim() && !id}<small role="status">{t('Нужна ссылка на видео YouTube')}</small>{/if}
  {#if offline.on}<small role="status">{t('Нет сети — YouTube недоступен')}</small>{/if}
  {#if error}<small role="status">{error}</small>{/if}
  <div class="actions">
    <button class="primary" type="submit" disabled={!id || offline.on}>{windowsClipText('Включить в плеере')}</button>
    {#if saved}<button type="button" class="quiet" onclick={forget}>{t('Забыть ссылку')}</button>{/if}
  </div>
</form>

<style>
  form, label { display:grid; gap:8px; min-width:0; }
  label { font-size:var(--fs-2); }
  input, button { min-height:36px; border:1px solid var(--border-strong); border-radius:var(--radius-s); font:inherit; }
  input { min-width:0; width:100%; box-sizing:border-box; padding:0 10px; background:var(--surface-1); color:var(--text); }
  .actions { display:flex; flex-wrap:wrap; gap:8px; }
  button { padding:0 12px; color:var(--text); }
  button.primary { color:#171717; background:#fff; font-weight:650; }
  button.quiet:hover { background:var(--hover); }
  button:disabled { opacity:.5; cursor:default; }
</style>
