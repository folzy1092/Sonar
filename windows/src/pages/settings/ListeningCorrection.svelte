<script lang="ts">
  import { untrack } from 'svelte'
  import Switch from '../../components/settings/Switch.svelte'
  import { t, lang } from '../../lib/i18n.svelte'
  import { api } from '../../lib/api'
  import { captureLibraryScope } from '../../lib/library-scope'
  import { importStamp } from '../../lib/save-mine.svelte'
  import { correction } from '../../lib/listening-details'
  import type { Listen } from '../../lib/listening-history'

  let { row, oncancel, oncommit }: { row: Listen; oncancel: () => void; oncommit: (row: Listen) => void } = $props()
  let seconds = $state<number | undefined>(untrack(() => row.listened_ms / 1000))
  let excluded = $state(untrack(() => !!row.excluded))
  let error = $state(false)
  let saving = $state(false)
  const original = $derived(row.original_ms ?? row.listened_ms)
  const format = $derived(new Intl.NumberFormat(lang(), { style:'unit', unit:'second', unitDisplay:'short', maximumFractionDigits:3 }))
  const edited = $derived(!!row.excluded || original !== row.listened_ms)
  const proposed = $derived(correction(row,seconds,excluded,Date.now()))
  const dirty = $derived(proposed && (proposed.listened_ms !== row.listened_ms || proposed.excluded !== !!row.excluded))

  async function apply(reset = false) {
    const edit = reset ? correction(row,original / 1000,false,Date.now()) : proposed
    if (saving || !edit) return
    const valid = captureLibraryScope()
    const stamp = importStamp()
    saving = true
    error = false
    try {
      await api.editListening(stamp,edit)
      if (valid() && stamp === importStamp()) oncommit({ ...row, original_ms: original, listened_ms:edit.listened_ms, excluded:edit.excluded })
    } catch {
      if (valid() && stamp === importStamp()) error = true
    } finally {
      saving = false
    }
  }
</script>

<div class="correction">
  <p>{t('Поправки действуют только на этом устройстве. Исходная запись сохранится.')}</p>
  <small>{t('Исходная длительность')} · {format.format(original / 1000)}</small>
  <label>{t('Длительность, с')}
    <input onkeydown={e => { if (e.key === 'Enter' && dirty) void apply() }} class="playlist-name" type="number" bind:value={seconds} required step="0.001" min="0.001" disabled={saving} />
  </label>
  <Switch title={t('Не учитывать в рекомендациях')} on={excluded} disabled={saving} onchange={v => excluded = v} />
  <div class="buttons">
    <button type="button" onclick={() => apply()} class="playlist-btn primary" disabled={!dirty || saving}>{t('Сохранить')}</button>
    <button type="button" class="playlist-btn ghost" disabled={saving} onclick={oncancel}>{t('Отмена')}</button>
    {#if edited}<button type="button" class="playlist-btn small" disabled={saving} onclick={() => apply(true)}>{t('Вернуть исходную запись')}</button>{/if}
  </div>
  {#if error}<p role="alert">{t('Не удалось выполнить операцию')}</p>{/if}
</div>

<style>
  @import '../playlist-actions.css';
  .correction { padding:var(--sp-3); background:var(--plate); border-radius:var(--radius-m) }
  .buttons, label { display:flex; align-items:center; gap:var(--sp-2); flex-wrap:wrap; margin-top:var(--sp-2) }
  .buttons .playlist-btn { max-width:100%; white-space:normal; height:auto; min-height:34px }
  p { margin:0 0 var(--sp-2); line-height:1.4 }
  small { color:var(--text-2); font-size:.94em }
  input { flex:1 1 6em }
</style>
