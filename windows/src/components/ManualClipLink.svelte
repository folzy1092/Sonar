<script lang="ts">
  // A direct YouTube video link, not a title or a search URL. The same player handles results and pasted links.
  import './clip-entry.css'
  import { clips, loadClipMemory } from '../lib/clips/session.svelte'
  import { manualVideoId, watchUrl } from '../lib/clips/manual-url'
  import { clipChoices, rememberClip } from '../lib/clips/memory'
  import { offline } from '../lib/offline.svelte'
  import { t } from '../lib/i18n.svelte'
  import { windowsClipText } from '../lib/clips/windows-copy'
  let { trackRef, onplay }: { trackRef: string; onplay?: () => void } = $props()
  let raw = $state<string | null>(null), error = $state('')
  const uid = $props.id()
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

<form class="clip-entry-form" onsubmit={play}>
  <label for="{uid}-url" class="clip-entry-label">{windowsClipText('Ссылка на YouTube')}</label>
  <div class="clip-entry-fields">
    <input id="{uid}-url" class="clip-entry-input" type="text" inputmode="url" autocomplete="off" autocapitalize="none" spellcheck="false"
      maxlength="2048" placeholder="youtube.com/watch?v=…" value={input}
      oninput={e => { raw = e.currentTarget.value; error = '' }} />
    <button class="clip-entry-button primary" type="submit" disabled={!id || offline.on}>{windowsClipText('Включить в плеере')}</button>
  </div>
  {#if input.trim() && !id}<small class="clip-entry-feedback" role="status">{t('Нужна ссылка на видео YouTube')}</small>{/if}
  {#if offline.on}<small class="clip-entry-feedback" role="status">{t('Нет сети — YouTube недоступен')}</small>{/if}
  {#if error}<small class="clip-entry-feedback" role="status">{error}</small>{/if}
  {#if saved}<button type="button" class="clip-entry-button quiet forget" onclick={forget}>{t('Забыть ссылку')}</button>{/if}
</form>

<style>
  .forget { justify-self: start; }
</style>
