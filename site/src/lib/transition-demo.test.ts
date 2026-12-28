import { curve } from './demo-graph'
import { readFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import { describe, expect, it } from 'vitest'
import { clip, frameAt, clock } from './transition-demo'
describe('owner’s recorded blend', () => {
  it('ships only the verified two-source edit and its shared sleeve', () => {
    const mp3=readFileSync(new URL('../../public'+clip.file,import.meta.url))
    expect(mp3.byteLength).toBe(751630)
    expect(createHash('sha256').update(mp3).digest('hex')).toBe('fd85d5ec741d3b63fc852b91cd6f7e1fbdc8195201749e5eab769423ac31ec8b')
    const cover=readFileSync(new URL('../assets/onda-andar-blend.jpg',import.meta.url))
    expect(createHash('sha256').update(cover).digest('hex')).toBe('9aae02937dcb2e6a2bee223687b8b2c6cd77e5cc81e29e27d59f0b69a841e219')
  })
  it('distinguishes source position, audio overlap, UI handoff and clip end', () => {
    expect([clip.start,clip.enterAt+clip.start,clip.incoming,clip.blend,clip.handoff,clip.seconds].map(clock)).toEqual(['2:19','2:21','0:01','0:11','0:13','0:23'])
    expect(clock(frameAt(clip.handoff).trackTime)).toBe('0:12')
    expect(clock(frameAt(clip.seconds).trackTime)).toBe('0:22')
  })
  it('seeks in either direction deterministically', () => {
    expect([0,13.66,13.67,23,10].map(s=>frameAt(s).incoming)).toEqual([false,false,true,true,false])
    expect([NaN,-2,99].map(s=>frameAt(s).progress)).toEqual([0,0,1])
    expect(curve(0).startsWith('M0,9.00')).toBe(true)
    expect(curve(1).endsWith('L360,9.00')).toBe(true)
  })
})
