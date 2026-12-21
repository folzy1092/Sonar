<script lang="ts">
  import { untrack } from 'svelte'
  import { deviceVideo } from '../lib/local-video/device.svelte'
  import { remoteFlags } from '../lib/remote-flags.svelte'
  import { t } from '../lib/i18n.svelte'

  const clipsOff = () => remoteFlags.off('clips')
  let { trackRef }: { trackRef: string } = $props()
  let picker: HTMLInputElement
  let pickerRef = '', error = $state('')
  let mayEnable = () => false
  const entry = $derived(deviceVideo.entry(trackRef))
  const display = $derived(deviceVideo.display?.ref === trackRef && deviceVideo.display.file === entry.file ? deviceVideo.display.state : null)
  $effect(() => { const ref = trackRef; error = ''; untrack(() => { void deviceVideo.load(ref) }) })
  function choose() {
    if (clipsOff()) return
    pickerRef = trackRef; error = ''
    const source = picker, ref = trackRef
    mayEnable = deviceVideo.chooseIntent(() => source.isConnected && trackRef === ref && (source.closest('details')?.open ?? true))
    void deviceVideo.choose(ref, picker, mayEnable).catch(() => { error = t('Не удалось открыть видеофайл') })
  }
</script>

<div class="clip-controls">
  <label><input type="checkbox" checked={deviceVideo.enabled} onchange={(e) => deviceVideo.toggle(e.currentTarget.checked)} />
    {t('Локальный видеофон')}</label>
  <div class="actions">
    <button type="button" onclick={choose}>{t('Выбрать видеофайл')}</button>
    <input bind:this={picker} type="file" accept="video/mp4,video/webm,video/quicktime,video/ogg,.m4v,.mkv" hidden
      onchange={(e) => { const input = e.currentTarget; if (!input.isConnected || clipsOff()) return; void deviceVideo.sessionFile(pickerRef, input.files?.[0], mayEnable); input.value = '' }} />
    {#if entry.state === 'permission'}
      <button type="button" onclick={() => deviceVideo.grant(trackRef)}>{t('Разрешить доступ к видео')}</button>
    {/if}
    {#if entry.handle || entry.file}
      <button type="button" onclick={() => { void deviceVideo.forget(trackRef).catch(() => error = t('Не удалось сохранить изменение')) }}>{t('Отвязать видео')}</button>
    {/if}
  </div>
  {#if entry.file}
    <span class="filename">{entry.file.name}</span>
    <label>{t('Смещение видео, с')}
      <input type="number" step="0.1" min="-600" max="600" value={entry.offset}
        onchange={(e) => { void deviceVideo.offset(trackRef, e.currentTarget.valueAsNumber) }} />
    </label>
    <small>{t('Плюс пропускает вступление видео, минус откладывает его начало.')}</small>
  {/if}
  <small role="status">{error ||
    (entry.state === 'missing' || entry.state === 'invalid' || display === 'failed' ? t('Не удалось открыть видеофайл') :
     entry.file && !deviceVideo.enabled ? t('Выключено') :
     display === 'loading' ? t('Загрузка…') :
     display === 'outside' ? t('Текущая позиция вне видео') :
     entry.file && !entry.persistent ? t('Фон доступен до закрытия приложения.') :
     t('Видео остается на этом устройстве. Играет только звук Sonar.'))}</small>
</div>

<style>
  .clip-controls { display: grid; gap: .5rem; min-width: 0; }
  .actions { display: flex; flex-wrap: wrap; gap: .5rem; }
  label { display: flex; align-items: center; gap: .5rem; }
  input[type='number'] { width: 6rem; }
  button, input { font: inherit; }
  button, input[type='number'] { min-height: 32px; border-radius: var(--radius-s); background: var(--hover); padding: 4px 10px; }
  button:hover { background: var(--press); }
  input[type='checkbox'] { accent-color: var(--accent); }
  button:focus-visible, input:focus-visible { outline: 2px solid currentColor; outline-offset: 2px; }
  small, .filename { overflow-wrap: anywhere; }
</style>
