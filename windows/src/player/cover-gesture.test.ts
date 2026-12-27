import { describe, expect, it } from 'vitest'
import { CoverGesture } from './cover-gesture'

const point = (clientX:number, clientY:number, pointerId=1) => ({ clientX, clientY, pointerId, pointerType:'touch', isPrimary:true })
const gesture = new CoverGesture()

describe('I06 · жест обложки', () => {
  it.each([[-80,8,'next'], [96,-25,'previous'], [1,-95,'queue'], [0,91,'back'],
    [64,64,null], [75,-90,null], [8,8,null], [0,-44,null]] as const)('%i × %i', (x,y,result) => {
    gesture.begin(point(0,0),400)
    expect(gesture.end(point(x,y))).toBe(result)
    expect(gesture.end(point(x,y))).toBeNull()
  })
  it('отмена, смена оси или направления и второй палец не завершают жест', () => {
    for (const cancel of [()=>gesture.cancel(), ()=>gesture.move(point(-80,0)), ()=>gesture.move(point(0,-90)),
      ()=>gesture.move(point(42,39)), ()=>gesture.begin({...point(0,0,2), isPrimary:false},400)]) {
      gesture.begin(point(0,0),400)
      gesture.move(point(60,0))
      cancel()
      expect(gesture.end(point(90,0))).toBeNull()
    }
    gesture.begin({...point(0,0),pointerType:'mouse'},320)
    expect(gesture.end(point(140,0))).toBeNull()
  })
})
