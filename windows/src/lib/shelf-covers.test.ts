import { describe, expect, it } from 'vitest'
import { collage, coverKey, type CoverSource } from './covers'
import { shelfCollages } from './shelf-covers'

const art = (n: number, album?: string): CoverSource => ({cover_url: `https://img/${n}.jpg`, album: album ? {ref: album} : null})
const range = (n: number, count: number) => Array.from({length: count}, (_, i) => art(n + i))
const overlap = (rows: string[][]) => rows.flat().length - new Set(rows.flat().map(coverKey)).size

describe('shared recommendation art', () => {
  it('uses only art from each real shelf and removes rich-pool preview repetition', () => {
    const rows = [range(0, 8), range(0, 12), range(0, 16)]
    const before = rows.map(r => collage(r))
    const after = shelfCollages(rows)
    expect(overlap(before)).toBe(8)
    expect(overlap(after)).toBe(0)
    expect(after.map(r => r.length)).toEqual([4, 4, 4])
    for (let i = 0; i < rows.length; i++) expect(after[i].every(url => rows[i].some(t => t.cover_url === url))).toBe(true)
    expect(shelfCollages(rows)).toEqual(after)
    expect(rows[1][0]).toEqual(art(0))
  })
  it('falls back to existing grid or single image when there are no alternatives', () => {
    const four = range(0, 4)
    expect(shelfCollages([four, four])).toEqual([collage(four), collage(four)])
    expect(shelfCollages([[art(0)], [art(0), art(1)], [], [art(0)]])).toEqual([[art(0).cover_url], [art(1).cover_url], [], [art(0).cover_url]])
  })
  it('shares album keys and pixel hashes across shelves but not flat/unknown fingerprints', () => {
    const hashes = (url: string) => url.includes('/1.') || url.includes('/2.') ? 'aaaaaaaaaaaaaaaa' : null
    expect(shelfCollages([[art(1)], [art(2), art(3)]], hashes)[1]).toEqual([art(3).cover_url])
    expect(shelfCollages([[art(1,'same')], [art(2,'same'), art(3)]])[1]).toEqual([art(3).cover_url])
    expect(shelfCollages([[art(1)], [art(2), art(3)]], () => '0000000000000000')[1]).toEqual([art(2).cover_url])
  })
  it('does not examine a larger distinct candidate window than existing per-card pixel lookup', () => {
    const looked: string[] = []
    shelfCollages([range(0, 50)], url => { looked.push(url); return null })
    expect(looked).toHaveLength(16)
  })
})
