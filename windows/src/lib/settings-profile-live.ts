import { invoke } from '@tauri-apps/api/core'
import { listen } from '@tauri-apps/api/event'
import { importScopeEpoch, onImportScopeChange } from './import-scope'
import { account } from './account.svelte'
import { confirm } from './confirm.svelte'
import { t } from './i18n.svelte'
import { settings } from './settings.svelte'
import { toast } from './toast.svelte'
import { lyrics, type LyricsSize, type LyricsMode, type LyricsStyle } from '../lyrics/lyrics.svelte'
import { encodeProfile, parseProfile, type Profile } from '../../../shared/settings-profile'
import { profileLabels } from '../../../shared/settings-profile-labels'

export async function exportProfile(): Promise<Profile> {
  const scopeToken=settings.verifiedProfileStamp()
  if(!scopeToken)throw 'profile_unavailable'
  const saved=await invoke<Record<string, string | boolean>>('settings_profile_v1_snapshot',{scopeToken})
  // Снимок после чтения БД, не временные значения ещё не загруженного плеера.
  const text=(key:string,fallback:string)=>typeof saved[key]==='string'?saved[key] as string:fallback
  const p:Profile={platform:'windows',values:{
    mode:text('wave.mode','own'), discovery:text('wave.discovery','medium'),language:text('wave.track_language','any'),
    genre:text('wave.genre','any'), lyricsSize:text('lyrics.size','L'),lyricsMode:text('lyrics.mode','words'),
    lyricsStyle:text('lyrics.style','blur'),animations:saved['appearance.animations']===false?'off':'on',
  }}
  encodeProfile(p)
  return p
}

let intent=0
let promptId:number|undefined
function cancelProfilePrompt() {
  if(promptId!==undefined && confirm.current?.id===promptId)confirm.answer(false)
  promptId=undefined
}
onImportScopeChange(()=>{++intent;cancelProfilePrompt()})
export function beginProfile() {cancelProfilePrompt();return {intent:++intent,epoch:importScopeEpoch(),scopeToken:settings.verifiedProfileStamp()}}
type Ticket=ReturnType<typeof beginProfile>
function current(ticket:Ticket){return ticket.intent===intent && ticket.epoch===importScopeEpoch()}
export async function reviewProfile(raw:string,ticket:Ticket=beginProfile()) {
  if(!current(ticket))return
  const p=parseProfile(raw,'windows')
  if(!p){toast.show(t('Профиль повреждён или предназначен для другой платформы'));return}
  if(!ticket.scopeToken){toast.show(t('Не удалось подтвердить текущий аккаунт для профиля. Подключись к интернету и попробуй снова.'));return}
  const owner=account.user?.id, v=p.values
  const rows=Object.entries(v).map(([k,val])=>t(profileLabels[k as keyof typeof profileLabels])+': '+val)
  const decision=confirm.ask({title:t('Применить этот профиль?'),text:rows.join(' · ')+'\n\n'+t('Заменятся только перечисленные настройки. Если понадобится вернуть прежние, сначала сохрани свой профиль в файл.')+' '+t('Общие настройки могут измениться и на других устройствах, если включена синхронизация.'),
    yes:t('Применить'),no:t('Отмена'),danger:true})
  const id=confirm.current?.id;promptId=id
  const accepted=await decision
  if(id===promptId)promptId=undefined
  if(!accepted || !current(ticket) || owner!==account.user?.id)return
  try {
    const committed=await invoke<Record<string,string|boolean>>('apply_settings_profile',{raw,scopeToken:ticket.scopeToken})
    if(!current(ticket) || owner!==account.user?.id)return
    settings.projectCommittedPreset(committed)
    if(v.lyricsSize)lyrics.size=v.lyricsSize as LyricsSize
    if(v.lyricsMode)lyrics.mode=v.lyricsMode as LyricsMode
    if(v.lyricsStyle)lyrics.style=v.lyricsStyle as LyricsStyle
    toast.show(t('Настройки применены'))
  } catch (error) {
    if (!current(ticket) || owner !== account.user?.id) return
    if (error === 'profile_stale' || error === 'profile_unavailable') toast.show(t('Аккаунт изменился. Открой файл настроек снова.'))
    else if (error === 'profile_conflict') toast.show(t('Сначала используйте настройки аккаунта, чтобы применить короткий пресет.'))
    else toast.show(t('Не удалось сохранить настройки'))
  }
}

export async function watchSettingsProfiles(initialScope?: Promise<boolean>) {
  let revision=0, offered=0
  const drain=async()=>{
    const order=++revision, epoch=importScopeEpoch()
    const raw=await invoke<string|null>('take_settings_profile')
    if(raw===null || order<=offered || epoch!==importScopeEpoch())return
    offered=order
    // Subscribe immediately. A pending launch link may race native initialization, but an
    // unresponsive read must never hold this entry point forever or adopt another session.
    if(initialScope && !settings.verifiedProfileStamp()){
      let timer: ReturnType<typeof setTimeout> | undefined
      try { await Promise.race([initialScope,new Promise(resolve=>{timer=setTimeout(resolve,2000)})]) }
      finally { clearTimeout(timer) }
    }
    if(order===offered && epoch===importScopeEpoch())void reviewProfile(raw)
  }
  await listen('settings-profile:ready',()=>{void drain().catch(()=>{})})
  await drain()
}
