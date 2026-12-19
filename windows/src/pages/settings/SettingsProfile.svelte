<script lang="ts">
 import {invoke} from '@tauri-apps/api/core'
 import {encodeProfile,shareURL} from '../../../../shared/settings-profile'
 import Card from '../../components/settings/Card.svelte'
 import {beginProfile,exportProfile,reviewProfile} from '../../lib/settings-profile-live'
 import {t} from '../../lib/i18n.svelte'
 import {toast} from '../../lib/toast.svelte'
 let input:HTMLInputElement
 let selection:ReturnType<typeof beginProfile> | undefined
 async function output(file:boolean) {
   try {
     const p=await exportProfile()
     if(file) { const saved=await invoke<string|null>('save_settings_profile',{raw:encodeProfile(p),title:t('Сохранить профиль в файл')})
       if(saved)toast.show(t('Сохранено: {file}',{file:saved}))
     } else { await navigator.clipboard.writeText(shareURL(p));toast.show(t('Ссылка скопирована')) }
   } catch {toast.show(t('Не удалось сохранить настройки'))}
 }
 async function pick() {
   const f=input.files?.[0],ticket=selection;input.value='';selection=undefined;if(!f || !ticket)return
   if(f.size>2050){await reviewProfile('',ticket);return}
   try {const bytes=new Uint8Array(await f.arrayBuffer());if(bytes.some(b=>b>127)){await reviewProfile('',ticket);return}
     await reviewProfile(new TextDecoder().decode(bytes).replace(/\r?\n$/,''),ticket)
   } catch {await reviewProfile('',ticket)}
 }
</script>
<Card title={t('Профиль настроек')} hint={t('Профиль не содержит паролей, аккаунтов или музыки.')}>
 <div class="profile-actions">
  <button onclick={()=>output(false)}>{t('Скопировать ссылку на настройки')}</button>
  <button onclick={()=>output(true)}>{t('Сохранить профиль в файл')}</button>
  <button onclick={()=>{selection=beginProfile();input.click()}}>{t('Открыть файл настроек')}</button>
  <input hidden type="file" accept=".sonarprefs" bind:this={input} onchange={pick} />
 </div>
</Card>
<style>.profile-actions{display:flex;flex-wrap:wrap;gap:8px;padding:12px}.profile-actions button{border:1px solid currentColor;border-radius:8px;padding:7px 10px;font:inherit;color:inherit;cursor:pointer;background:transparent}.profile-actions button:focus-visible{outline:2px solid currentColor;outline-offset:2px}</style>
