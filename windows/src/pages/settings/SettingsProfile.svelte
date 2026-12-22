<script lang="ts">
  import { tick } from 'svelte'
  import { invoke } from '@tauri-apps/api/core'
  import { shareURL } from '../../../../shared/settings-profile'
  import Card from '../../components/settings/Card.svelte'
  import SettingsProfileV2Review from './SettingsProfileV2Review.svelte'
  import { beginProfile, exportProfile, reviewProfile } from '../../lib/settings-profile-live'
  import { importScopeEpoch, onImportScopeChange } from '../../lib/import-scope'
  import {
    profileImportGate, profileMayApply, publishProfileV2Overlay, readProfileFile,
    type ProfileIntent, type ProfileV2Overlay, type ProfileV2Preview,
  } from '../../lib/settings-profile-v2-live'
  import { DEFAULTS } from '../../lib/settings.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { toast } from '../../lib/toast.svelte'

  const gate = profileImportGate(importScopeEpoch)
  const languageDefault = DEFAULTS['general.language']
  const staleMessage = 'Аккаунт изменился. Открой файл настроек снова.'
  const invalidMessage = 'Файл настроек повреждён или не поддерживается.'
  type Selection = { intent: ProfileIntent; legacy: ReturnType<typeof beginProfile> }
  type Review = { intent: ProfileIntent; preview: ProfileV2Preview; resetting: boolean }
  let input: HTMLInputElement
  let openButton: HTMLButtonElement
  let resetButton: HTMLButtonElement
  let selection: Selection | undefined
  let review = $state<Review | null>(null)
  let saving = $state(false), loading = $state(false), applying = $state(false)
  let reviewHost = $state<HTMLElement>()

  function readError(error: unknown) {
    const value = typeof error === 'string' ? error : ''
    if (value === 'profile_stale') toast.show(t(staleMessage))
    else if (value === 'profile_unavailable') toast.show(t('Не удалось подтвердить текущий аккаунт для профиля. Подключись к интернету и попробуй снова.'))
    else if (value === 'profile_too_large') toast.show(t('Файл настроек больше 64 КБ.'))
    else if (value === 'profile_wrong_platform:ios' || value === 'profile_wrong_platform:android') {
      const platform = value.endsWith(':ios') ? 'iPhone' : 'Android'
      toast.show(t('Этот файл настроек для {platform}, а не для Windows.', { platform }))
    } else toast.show(t(invalidMessage))
  }

  async function copyPreset() {
    const epoch = importScopeEpoch()
    try {
      const preset = await exportProfile()
      if (epoch !== importScopeEpoch()) return
      await navigator.clipboard.writeText(shareURL(preset))
      if (epoch === importScopeEpoch()) toast.show(t('Ссылка скопирована'))
    } catch (error) {
      if (epoch !== importScopeEpoch()) return
      if (error === 'profile_unavailable') readError(error)
      else toast.show(t('Не удалось сохранить настройки'))
    }
  }

  async function saveFull() {
    if (saving || applying) return
    saving = true
    const epoch = importScopeEpoch()
    try {
      const saved = await invoke<string | null>('save_settings_profile_v2', { title: t('Сохранить профиль в файл'), languageDefault })
      if (saved && epoch === importScopeEpoch()) toast.show(t('Сохранено: {file}', { file: saved }))
    } catch {
      if (epoch === importScopeEpoch()) toast.show(t('Не удалось сохранить настройки'))
    } finally { saving = false }
  }

  function clearReview(restoreFocus: boolean) {
    const previous = review
    gate.cancel()
    review = null
    if (restoreFocus && previous) void tick().then(() => {
      if (document.activeElement === document.body || reviewHost?.contains(document.activeElement)) {
        (previous.resetting ? resetButton : openButton)?.focus({ preventScroll: true })
      }
    })
  }
  $effect(() => {
    const unsubscribe = onImportScopeChange(() => {
      if (review || selection || loading) toast.show(t(staleMessage))
      clearReview(false)
    })
    return () => { unsubscribe(); gate.cancel() }
  })

  async function showPreview(intent: ProfileIntent, request: Promise<ProfileV2Preview>, resetting: boolean) {
    try {
      const preview = await request
      if (gate.current(intent)) review = { intent, preview, resetting }
    } catch (error) { if (gate.current(intent)) readError(error) }
  }

  function chooseFile() {
    if (selection || loading || applying) return
    selection = { intent: gate.begin(), legacy: beginProfile() }
    input.click()
  }

  async function pick() {
    const file = input.files?.[0], started = selection
    input.value = ''
    selection = undefined
    if (!file || !started || !gate.current(started.intent)) return
    loading = true
    try {
      const result = await readProfileFile(file)
      if (!gate.current(started.intent)) return
      if (result.kind === 'preset') await reviewProfile(result.raw, started.legacy)
      else if (result.kind === 'full') {
        await showPreview(started.intent, invoke<ProfileV2Preview>('preview_settings_profile_v2', { bytes: Array.from(result.bytes), languageDefault }), false)
      } else if (result.kind === 'too-large') readError('profile_too_large')
      else readError('profile_invalid')
    } finally { loading = false }
  }

  async function previewReset() {
    if (selection || loading || applying) return
    const intent = gate.begin()
    beginProfile() // A newer manual intent supersedes the older V1 preview.
    loading = true
    try {
      await showPreview(intent, invoke<ProfileV2Preview>('preview_reset_settings_profile_v2', { languageDefault }), true)
    } finally { loading = false }
  }

  async function apply() {
    const current = review
    if (!current || applying || saving || !gate.current(current.intent) || !profileMayApply(current.preview)) return
    applying = true
    try {
      const result = await gate.confirm(current.intent, () => invoke<ProfileV2Overlay>('apply_settings_profile_v2', { token: current.preview.token }))
      if (result.applied) {
        publishProfileV2Overlay(result.value)
        toast.show(t(current.preview.allowPartial ? 'Доступные настройки применены' : 'Настройки применены'))
      }
    } catch (error) {
      if (review?.intent === current.intent && current.intent.epoch === importScopeEpoch()) {
        if (error === 'profile_stale' || error === 'profile_unavailable') readError(error)
        else toast.show(t('Не удалось сохранить настройки'))
      }
    } finally {
      applying = false
      if (review?.intent === current.intent) clearReview(true)
    }
  }
</script>

<Card title={t('Профиль настроек')} hint={t('Профиль не содержит паролей, аккаунтов или музыки.')}>
  <div class="profile-actions">
    <button type="button" onclick={saveFull} disabled={saving || applying}>{t('Сохранить профиль в файл')}</button>
    <button type="button" bind:this={openButton} onclick={chooseFile} disabled={loading || applying}>{t('Открыть файл настроек')}</button>
    <button type="button" bind:this={resetButton} onclick={previewReset} disabled={loading || applying}>{t('Использовать настройки аккаунта')}</button>
  </div>
  <div class="preset">
    <button type="button" onclick={copyPreset}>{t('Скопировать короткий пресет')}</button>
    <small>{t('Ссылка переносит только несколько настроек, не полный профиль.')}</small>
  </div>
  <input hidden type="file" accept=".sonarprefs" bind:this={input} onchange={pick} oncancel={() => { selection = undefined }} />
</Card>
{#if review}
  <div bind:this={reviewHost}>
    <SettingsProfileV2Review preview={review.preview} resetting={review.resetting} {applying} {saving}
      oncancel={() => clearReview(true)} onapply={apply} onbackup={saveFull} />
  </div>
{/if}

<style>
  .profile-actions, .preset { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; padding: 10px 0; }
  .preset { border-top: 1px solid var(--card-line); }
  small { color: var(--text-3); }
  button { border: 1px solid currentColor; border-radius: 8px; padding: 7px 10px; font: inherit; color: inherit; cursor: pointer; }
  button:focus-visible { outline: 2px solid currentColor; outline-offset: 2px; }
  button:disabled { opacity: .55; cursor: default; }
</style>
