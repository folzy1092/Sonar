import {afterEach,expect,it,vi} from 'vitest'
import {afterWorkspacePaint} from './workspace-start'

function fixture(hidden:boolean) {
  const callbacks=new Map<number,()=>void>()
  const doc=Object.assign(new EventTarget(),{
    hidden,stage:false,splash:true,
    querySelector:()=>doc.stage?{}:null,
    getElementById:()=>({classList:{contains:()=>!doc.splash}})
  })
  let id=0
  vi.stubGlobal('requestAnimationFrame',(cb:()=>void)=>{callbacks.set(++id,cb);return id})
  vi.stubGlobal('cancelAnimationFrame',(id:number)=>callbacks.delete(id))
  vi.stubGlobal('document',doc)
  function step(){
    const next=[...callbacks.values()]
    callbacks.clear()
    for(const cb of next) cb()
  }
  function show(value:boolean) {
    doc.hidden=!value
    doc.dispatchEvent(new Event('visibilitychange'))
  }
  const load=vi.fn()
  const stop=afterWorkspacePaint(load)
  return {doc,step,show,load,stop,callbacks}
}
afterEach(()=>vi.unstubAllGlobals())

it('T08 · ждёт интерактивного кадра и не повторяет чтение после возврата из трея',()=>{
  const {doc,step,show,load,callbacks}=fixture(false)
  step()
  doc.stage=true
  step(); step()
  expect(load).not.toHaveBeenCalled()
  doc.splash=false
  step()
  expect(load).not.toHaveBeenCalled()
  step()
  show(false);show(true);step();step()
  expect(load).toHaveBeenCalledTimes(1)
  expect(callbacks.size).toBe(0)
})
it('T08 · скрытое окно не крутит таймер и отменяет отложенную работу при закрытии',()=>{
  const {doc,step,show,stop,load,callbacks}=fixture(true)
  doc.stage=true
  doc.splash=false
  expect(callbacks.size).toBe(0)
  show(true);step();show(false)
  expect(callbacks.size).toBe(0)
  show(true);step();stop();step()
  expect(load).not.toHaveBeenCalled()
})
