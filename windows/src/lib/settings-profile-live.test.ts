import {beforeEach,describe,expect,it,vi} from 'vitest'
const m=vi.hoisted(()=>({invoke:vi.fn(),ask:vi.fn(),toast:vi.fn(),reload:vi.fn(),mirror:vi.fn(), stamp:vi.fn(()=> 'v2-test' as string|undefined),account:{user:{id:1}},lyrics:{mode:'words',size:'L'}}))
vi.mock('@tauri-apps/api/event',()=>({listen:vi.fn()}))
vi.mock('@tauri-apps/api/core',()=>({invoke:m.invoke}))
vi.mock('./account.svelte',()=>({account:m.account}))
vi.mock('./confirm.svelte',()=>({confirm:{ask:m.ask}}))
vi.mock('./i18n.svelte',()=>({t:(v:string)=>v}))
vi.mock('./settings.svelte',()=>({settings:{reload:m.reload,projectCommittedPreset:m.mirror,verifiedProfileStamp:m.stamp}}))
vi.mock('./toast.svelte',()=>({toast:{show:m.toast}}))
vi.mock('../lyrics/lyrics.svelte',()=>({lyrics:m.lyrics}))
import {invalidateImportScope} from './import-scope'
import {beginProfile,exportProfile,reviewProfile,watchSettingsProfiles} from './settings-profile-live'
describe('настройки: в хранилище только после подтверждения',()=>{
 beforeEach(()=>{vi.clearAllMocks();m.account.user={id:1};m.lyrics.mode='words'})
 it('export projects only public values; omitted keys get real defaults',async()=>{
   m.invoke.mockResolvedValueOnce({'wave.mode':'focus','token':'private','obs.token':'secret','profile.name':'nickname','appearance.animations':false})
   const result=await exportProfile()
   expect(m.invoke).toHaveBeenCalledWith('settings_profile_v1_snapshot',{scopeToken:'v2-test'})
   expect(result.values).toEqual({mode:'focus',discovery:'medium',genre:'any',language:'any',lyricsSize:'L',lyricsMode:'words',lyricsStyle:'blur',animations:'off'})
 })
 it('copy never requests an unscoped snapshot from an unverified renderer',async()=>{
   m.stamp.mockReturnValueOnce(undefined)
   await expect(exportProfile()).rejects.toBe('profile_unavailable')
   expect(m.invoke).not.toHaveBeenCalled()
 })
 it('foreign types and malformed profiles do not trigger confirmation',async()=>{
   await reviewProfile('v1.ios.mode=own')
   await reviewProfile('v1.windows.mode=own~oauth=anything')
   expect(m.ask).not.toHaveBeenCalled();expect(m.invoke).not.toHaveBeenCalled()
 })
 it('reject and change of account never write',async()=>{
   m.ask.mockResolvedValueOnce(false)
   await reviewProfile('v1.windows.mode=own')
   m.ask.mockImplementationOnce(()=>{m.account.user={id:2};return true})
   await reviewProfile('v1.windows.mode=own')
   expect(m.invoke).not.toHaveBeenCalled()
 })
 it('same user relogin invalidates chooser and late confirm',async()=>{
   const before=beginProfile()
   invalidateImportScope()
   await reviewProfile('v1.windows.mode=fun',before)
   expect(m.ask).not.toHaveBeenCalled()
   m.ask.mockImplementationOnce(()=>{invalidateImportScope();return true})
   await reviewProfile('v1.windows.mode=fun')
   expect(m.invoke).not.toHaveBeenCalled()
 })
 it('late native completion after A/B/A must not overwrite live settings or success state',async()=>{
   m.ask.mockResolvedValueOnce(true)
   m.invoke.mockImplementationOnce(async()=>{invalidateImportScope();invalidateImportScope();return {'lyrics.mode':'lines'}})
   await reviewProfile('v1.windows.lyricsMode=lines')
   expect(m.lyrics.mode).toBe('words');expect(m.mirror).not.toHaveBeenCalled();expect(m.toast).not.toHaveBeenCalled()
 })
 it('cold launch cannot adopt a new epoch while waiting for the initial native scope',async()=>{
   let ready!:(value:boolean)=>void
   const firstScope=new Promise<boolean>(resolve=>{ready=resolve})
   m.stamp.mockReturnValue(undefined);m.invoke.mockResolvedValueOnce('v1.windows.mode=fun')
   try {
     const started=watchSettingsProfiles(firstScope)
     await vi.waitFor(()=>expect(m.stamp).toHaveBeenCalled())
     invalidateImportScope();invalidateImportScope();m.stamp.mockReturnValue('v2-next')
     ready(true);await started
     expect(m.ask).not.toHaveBeenCalled()
   } finally { ready(false);m.stamp.mockReturnValue('v2-test') }
 })
 it('cold launch with unresponsive native scope times out without applying',async()=>{
   vi.useFakeTimers();m.stamp.mockReturnValue(undefined)
   m.invoke.mockResolvedValueOnce('v1.windows.mode=fun')
   try {
     const started=watchSettingsProfiles(new Promise(()=>{}))
     await vi.advanceTimersByTimeAsync(2100);await started
     expect(m.ask).not.toHaveBeenCalled();expect(m.toast).toHaveBeenCalled()
     expect(m.invoke).toHaveBeenCalledTimes(1)
   } finally { m.stamp.mockReturnValue('v2-test');vi.useRealTimers() }
 })
 it('normal apply projects only committed preset values without reloading private/unrelated settings',async()=>{
   m.ask.mockResolvedValueOnce(true);m.invoke.mockResolvedValueOnce({'lyrics.mode':'lines'})
   await reviewProfile('v1.windows.lyricsMode=lines')
   expect(m.reload).not.toHaveBeenCalled()
   expect(m.mirror).toHaveBeenCalledWith({'lyrics.mode':'lines'})
 })
 it('confirm applies once through storage; UI follows successful commit only',async()=>{
   m.ask.mockResolvedValue(true);m.invoke.mockResolvedValueOnce({'lyrics.mode':'lines'})
   await reviewProfile('v1.windows.lyricsMode=lines')
   expect(m.invoke).toHaveBeenCalledWith('apply_settings_profile',{raw:'v1.windows.lyricsMode=lines',scopeToken:'v2-test'})
   expect(m.mirror).toHaveBeenCalledTimes(1);expect(m.lyrics.mode).toBe('lines')
   m.invoke.mockRejectedValueOnce(new Error('offline disk'))
   await reviewProfile('v1.windows.lyricsMode=words')
   expect(m.lyrics.mode).toBe('lines');expect(m.toast).toHaveBeenLastCalledWith('Не удалось сохранить настройки')
 })
})
