import { describe, expect, it } from 'vitest'
import { menuPosition } from './track-menu-position'

describe('track menu placement', () => {
  const box = {left:0,top:0,width:800,height:600}
  const low = {left:12,right:48,top:530,bottom:570}
  it('pins short, long and delayed content to the lower trigger', () => {
    let p = menuPosition(box,low,480)
    for (const height of [88,130,1700,94,400]) {
      p=menuPosition(box,low,height,p)
      expect(p.above).toBe(true)
      expect(p.top+Math.min(height,p.maxHeight)).toBe(low.top)
      expect(p.top).toBeGreaterThanOrEqual(8)
    }
  })
  it('opens down from the top of a narrow shifted viewport', () => {
    expect(menuPosition({left:100,top:25,width:215,height:360},{left:297,right:309,top:45,bottom:64},820))
      .toMatchObject({left:108,width:199,top:64,above:false,maxHeight:313})
  })
  it('moves to the other side when resize leaves only one usable side', () => {
    expect(menuPosition(box,{...low,top:18,bottom:54},410,menuPosition(box,low,420)))
      .toMatchObject({above:false,top:54})
  })
  it.each([1,1.25,1.5])('clamps both axes for context clicks at %s scale', zoom => {
    const b={...box,width:780/zoom,height:535/zoom}
    for(const x of [0,34,b.width-2,b.width]) for(const y of [0,40,b.height-3,b.height]){
      const p=menuPosition(b,{top:y,bottom:y,left:x,right:x},870)
      expect(p.left).toBeGreaterThanOrEqual(8);expect(p.top).toBeGreaterThanOrEqual(8)
      expect(p.left+p.width).toBeLessThanOrEqual(b.width-8+1e-8)
      expect(p.top+p.maxHeight).toBeLessThanOrEqual(b.height-8+1e-8)
    }
  })
})
