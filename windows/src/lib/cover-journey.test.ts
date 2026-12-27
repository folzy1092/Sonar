import { expect,it,vi } from 'vitest'
import { coverFrame, moveCover } from './cover-journey'

it('H07 · связывает разные центры и радиусы, учитывает перемещение нижней панели',()=>{
  const list={left:40,top:225,width:44,radius:6}
  const mini={left:75,top:521,width:46,radius:23}
  const full={left:325,top:55,width:420,radius:14}
  expect(coverFrame(list,mini,-1)).toEqual(list)
  expect(coverFrame(list,mini,.5)).toEqual({left:57.5,top:373,width:45,radius:14.5})
  expect(coverFrame(list,{...mini,top:501},1).top).toBe(501)
  expect(coverFrame(mini,full,1.1)).toEqual(full)
  expect(coverFrame(full,mini,1)).toEqual(mini)
})
it('H07 · без движения даже не читает исходную обложку',()=>{
  const query = vi.fn()
  vi.stubGlobal('document',{querySelector:query})
  vi.stubGlobal('matchMedia',()=>({matches:true}))
  vi.stubGlobal('requestAnimationFrame',vi.fn())
  try {
    moveCover('open',()=>true)
    expect(query).not.toHaveBeenCalled()
  } finally { vi.unstubAllGlobals() }
})
