import { afterEach, describe, expect, it, vi } from 'vitest'

const m=vi.hoisted(()=>({ restart: vi.fn(), spawn: vi.fn(), visible: vi.fn(()=>({right:10,top:10,width:10,height:10})), get:vi.fn(()=> 'classic') }))
vi.mock('./settings.svelte',()=>({settings:{get:m.get}}))
vi.mock('../player/player.svelte',()=>({player:{}}))
vi.mock('./fx-layer',()=>({restart:m.restart,spawn:m.spawn,visible:m.visible}))
vi.mock('./motion',()=>({reducedMotion:()=>false}))

const { trackChange, fx }=await import('./track-fx.svelte')
const { likeFx }=await import('./like-fx')
class Sample {
  dataset: Record<string,string>={}
  inside={closest:()=>this}
  outside={closest:()=>null}
  querySelectorAll(){return [this.inside,this.outside]}
}
afterEach(()=> {vi.unstubAllGlobals();vi.clearAllMocks()})
describe('explicit preview effects',()=>{
  it('uses the clicked variant before persistence, and excludes preview from live track changes',()=>{
    const sample=new Sample()
    const html={dataset:{fxTrack:'classic'}}
    vi.stubGlobal('HTMLElement', Sample)
    vi.stubGlobal('document',{documentElement:html,querySelectorAll:()=>[sample.inside,sample.outside]})
    trackChange(sample as unknown as HTMLElement, 'signal')
    expect(sample.dataset.fxTrack).toBe('signal')
    expect(html.dataset.fxTrack).toBe('classic')
    expect(fx.barsStartedAt).toBe(0)
    expect(m.restart).toHaveBeenCalledWith(sample.inside,'fx-run',520)
    m.restart.mockClear()
    trackChange()
    expect(m.restart).toHaveBeenCalledExactlyOnceWith(sample.outside,'fx-run',450)
  })
  it('uses preview like mode even when current profile has another mode',()=>{
    expect(likeFx({} as HTMLElement,'tactile')).toBe(true)
    expect(m.spawn).toHaveBeenCalledWith(expect.anything(),'<i></i>','fx-led',640)
    expect(m.restart).not.toHaveBeenCalled()
  })
})
