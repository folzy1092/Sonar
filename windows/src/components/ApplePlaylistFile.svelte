<script lang="ts">
  import { onDestroy } from 'svelte'
  import Icon from './Icon.svelte'
  import SonarSelect from './SonarSelect.svelte'
  import '../pages/playlist-actions.css'
  import { t } from '../lib/i18n.svelte'
  import { settings } from '../lib/settings.svelte'
  import { offline } from '../lib/offline.svelte'
  import { importScopeEpoch, onImportScopeChange } from '../lib/import-scope'
  import { openAppleFile } from '../lib/import.svelte'
  import { APPLE_XML_MAX_BYTES, parseApplePlaylistXml, parseCatalogPlaylistJson, materializeFileList, type FileList } from '../lib/apple-playlist-file'

  let picker:HTMLInputElement
  let choices=$state.raw<FileList[]>([]), selection=$state(0), busy=$state(false), error=$state('')
  let selectedEpoch=-1, generation=0
  function reset() {generation++; choices=[]; selection=0; busy=false; error=''}
  const off=onImportScopeChange(reset)
  onDestroy(()=>{off();generation++})
  async function pick(file:File|undefined) {
    if(!file) return
    reset(); selectedEpoch=importScopeEpoch()
    const n=generation
    busy=true
    try {
      if(file.size>APPLE_XML_MAX_BYTES)throw Error('Файл превышает лимит: 2 МБ или 2000 треков.')
      const bytes = new Uint8Array(await file.arrayBuffer())
      const rows = file.name.toLowerCase().endsWith('.json') ? parseCatalogPlaylistJson(bytes) : parseApplePlaylistXml(bytes)
      if(n===generation && selectedEpoch===importScopeEpoch()) choices=rows
    } catch(e) {if(n===generation)error=e instanceof Error?e.message:'Нужен XML плейлиста из Apple Music или iTunes.'}
    finally {if(n===generation)busy=false}
  }
  async function confirm() {
    const list=choices[selection], stamp=settings.verifiedProfileStamp(), n=generation
    if(!list || busy || offline.on || selectedEpoch!==importScopeEpoch())return
    if(!stamp){error='Аккаунт изменился. Начни перенос заново.';return}
    busy=true; error=''
    try {
      const result=await materializeFileList(list)
      if(n!==generation || selectedEpoch!==importScopeEpoch() || stamp!==settings.verifiedProfileStamp()) return
      openAppleFile(result,stamp)
    } catch(e) {if(n===generation)error=e instanceof Error?e.message:'Нужен XML плейлиста из Apple Music или iTunes.'}
    finally {if(n===generation)busy=false}
  }
</script>

<section class="xml-choice" aria-label={t("Выбрать файл плейлиста")}>
  <input hidden type="file" accept=".xml,.json,application/xml,text/xml,application/json" bind:this={picker}
    onchange={() => { const f=picker.files?.[0]; picker.value=''; void pick(f) }} />
  <button type="button" class="btn playlist-btn ghost press" disabled={busy} onclick={() => picker.click()}>
    <Icon name="playlist" size={16}/> {t('Выбрать файл плейлиста')}
  </button>
  {#if choices.length}
    {#if choices.length>1}
      <SonarSelect label={t('Плейлист')} value={String(selection)}
        options={choices.map((c,i)=>({id:String(i),label:c.title}))} onchange={v=>selection=Number(v)} />
    {:else}<b>{choices[0].title}</b>{/if}
    <small>{t('Файл остается на устройстве. После подтверждения Sonar ищет совпадения по названиям и исполнителям.')}</small>
    <div>
      <button type="button" class="btn playlist-btn press" disabled={busy || offline.on || !choices[selection]?.rows.some(Boolean)} onclick={confirm}>{t('Найти совпадения')}</button>
      <button type="button" class="btn playlist-btn ghost press" onclick={reset}>{t('Отмена')}</button>
    </div>
    {#if !choices[selection]?.rows.some(Boolean)}<small>{t('Нет треков с названием и исполнителем.')}</small>{/if}
  {/if}
  {#if error}<small role="alert">{t(error)}</small>{/if}
</section>

<style>
  .xml-choice { display:grid; justify-items:start; gap:8px; color:var(--text); }
  small { color:var(--text-2); }
</style>
