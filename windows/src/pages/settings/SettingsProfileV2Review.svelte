<script lang="ts">
  import { isMac } from '../../lib/desktop-platform'
  import { onMount } from 'svelte'
  import { t } from '../../lib/i18n.svelte'
  import { profileMayApply, type ProfileV2Preview, type ProfileV2Row, type ProfileV2Value } from '../../lib/settings-profile-v2-live'

  let { preview, resetting, applying, saving, oncancel, onapply, onbackup }: {
    preview: ProfileV2Preview
    resetting: boolean
    applying: boolean
    saving: boolean
    oncancel: () => void
    onapply: () => void
    onbackup: () => void
  } = $props()
  const uid = $props.id()
  let dialog: HTMLDialogElement
  let dismiss: HTMLButtonElement
  const blocked = $derived(preview.rows.some(row => !!row.blocked))
  const canApply = $derived(profileMayApply(preview))
  const groups = $derived.by(() => {
    const result = new Map<string, ProfileV2Row[]>()
    for (const row of preview.rows) {
      const items = result.get(row.group)
      if (items) items.push(row)
      else result.set(row.group, [row])
    }
    return [...result]
  })
  const groupLabels: Record<string, string> = {
    portable: 'Сохранится для других устройств', general: 'Общие', appearance: 'Интерфейс', interface: 'Интерфейс', layout: 'Раскладка', player: 'Плеер', windows: isMac ? 'macOS' : 'Windows',
    mini: 'Мини-плеер', queue: 'Очередь', gestures: 'Жесты', controls: 'Управление',
    lyrics: 'Текст песни', audio: 'Звук', sound: 'Звук', playback: 'Воспроизведение', mix: 'Sonar Mix',
  }
  const valueLabels: Record<string, string> = {
    dark: 'Тёмная', light: 'Светлая', system: 'Как в системе', on: 'Включено', off: 'Выключено',
    yes: 'Да', no: 'Нет', none: 'Нет', auto: 'Авто', words: 'По словам', lines: 'По строкам',
  }
  function display(value: ProfileV2Value): string {
    if (value === null || value === '') return '—'
    if (typeof value === 'boolean') return t(value ? 'Включено' : 'Выключено')
    if (typeof value === 'number') return String(value)
    if (Array.isArray(value)) return value.length ? value.map(display).join(' · ') : '—'
    return t(Object.hasOwn(valueLabels, value) ? valueLabels[value] : value)
  }

  onMount(() => {
    const modal = dialog
    modal.showModal()
    dismiss.focus()
    return () => { if (modal.open) modal.close() }
  })
</script>

<dialog closedby="any"
  bind:this={dialog}
  aria-modal="true"
  aria-labelledby="{uid}-title"
  aria-describedby="{uid}-hint"
  oncancel={(event) => { event.preventDefault(); if (!applying) oncancel() }}
  onkeydown={(event) => {
    // Тот же Escape не должен закрыть экран настроек в App.svelte.
    if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); if (!applying) oncancel() }
  }}
>
  <div class="review">
    <header>
      <h2 id="{uid}-title">{t(resetting ? 'Использовать настройки аккаунта' : 'Применить этот профиль?')}</h2>
      <p class="platform">{isMac ? 'macOS' : 'Windows'} <span aria-hidden="true">·</span> {t('Только на этом устройстве')}</p>
      <p id="{uid}-hint">{t(resetting
        ? 'Локальные настройки будут сняты. Настройки аккаунта не изменятся.'
        : 'Файл заменит перечисленные настройки только на этом устройстве для текущего аккаунта. Другие устройства не изменятся.')}</p>
      <p>{t('Если понадобится вернуть прежние, сначала сохрани свои настройки в файл.')}</p>
    </header>
    <div class="changes" aria-label={t('Что изменится')}>
      {#each groups as [group, rows] (group)}
        <section>
          <h3>{t(groupLabels[group] ?? group)}</h3>
          <dl>
            {#each rows as row (row.key)}
              <dt>{group === 'portable' ? row.key : t(row.label ?? row.key)}</dt>
              <dd>
                <span class="old">{display(row.before)}</span><span class="arrow" aria-hidden="true">→</span>
                <span class="new">{display(row.after)}</span>
                {#if row.blocked}<small class="reason">{t(row.blocked)}</small>{/if}
              </dd>
            {/each}
          </dl>
        </section>
      {:else}
        <p>{t('Значения не меняются.')}</p>
      {/each}
    </div>
    {#if blocked}<p class="reason" role="status">{t(canApply
      ? 'Отмеченные настройки недоступны на этом аккаунте и не будут применены.'
      : 'Часть настроек недоступна на этом аккаунте. Ничего не изменится.')}</p>{/if}
    <footer>
      <button type="button" class="backup" onclick={onbackup} disabled={saving || applying}>{t('Сохранить текущие настройки')}</button>
      <button type="button" bind:this={dismiss} onclick={oncancel} disabled={applying}>{t('Отмена')}</button>
      <button type="button" class="apply" onclick={onapply} disabled={!canApply || applying || saving}>{t(blocked && canApply ? 'Применить доступные настройки' : 'Применить настройки')}</button>
    </footer>
  </div>
</dialog>

<style>
  dialog {
    width: min(660px, calc(100vw - 32px)); max-height: min(80vh, 740px); padding: 0;
    color: var(--text); background: var(--surface-1, #202127); border: 1px solid var(--border-strong, #45454c);
    border-radius: var(--radius-l, 18px); box-shadow: 0 24px 60px rgb(0 0 0 / 45%);
  }
  dialog::backdrop { background: rgb(0 0 0 / 54%); }
  .review { display: flex; flex-direction: column; max-height: min(80vh, 740px); gap: 12px; padding: 20px; }
  h2, h3 { margin: 0; }
  h2 { font-size: 1.25em; }
  h3 { font-size: 1em; margin-bottom: 5px; }
  p { margin: 6px 0 0; color: var(--text-2); overflow-wrap: anywhere; }
  .platform { color: var(--text-3); font-weight: 650; }
  .changes { min-height: 0; overflow-y: auto; overscroll-behavior: contain; border-block: 1px solid var(--card-line); padding: 9px 0; }
  section + section { margin-top: 12px; }
  dl { display: grid; grid-template-columns: minmax(0, 5fr) minmax(0, 6fr); gap: 4px 12px; margin: 0; }
  dt, dd { min-width: 0; overflow-wrap: anywhere; margin: 0; }
  dd { display: flex; flex-wrap: wrap; gap: 2px 6px; }
  .old { color: var(--text-3); }
  .arrow { color: var(--text-2); }
  .new { font-weight: 650; }
  .reason { color: var(--danger, #f99494); }
  dd .reason { flex: 0 0 100%; }
  footer { display: flex; gap: 8px; justify-content: flex-end; flex-wrap: wrap; }
  button { border: 1px solid var(--border-strong); border-radius: var(--radius-m, 10px); padding: 7px 12px; }
  button:hover:not(:disabled) { background: var(--hover); }
  button:focus-visible { outline: 2px solid currentColor; outline-offset: 2px; }
  button:disabled { opacity: .55; }
  .backup { margin-right: auto; }
  .apply { font-weight: 700; }
</style>
