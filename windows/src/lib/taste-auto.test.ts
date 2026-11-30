// Стор «Вкуса»: фильтр новинок — при пустой истории лента как раньше, иначе оттенки; «Нет» на оттенке чистит очередь.
import { beforeEach, describe, expect, it, vi } from 'vitest'

const h = vi.hoisted(() => ({
  prefs: {} as Record<string, { name: string; level: string }>,
  sources: { artists: [] as unknown[], edges: [] as unknown[] },
  calls: 0,
  dropped: [] as string[][],
}))

vi.mock('./tauri', () => ({ isTauri: true }))
vi.mock('./api', () => ({ api: { tasteSources: async () => (h.calls++, h.sources) } }))
vi.mock('./artist-map/api', () => ({ mapApi: { graph: async () => ({ nodes: [], edges: [] }), neighbors: async () => [] } }))
vi.mock('./settings.svelte', () => ({
  settings: {
    get: (k: string) => (k === 'wave.artist_prefs' ? h.prefs : {}),
    set: (k: string, v: typeof h.prefs) => {
      if (k === 'wave.artist_prefs') h.prefs = v
    },
  },
}))
vi.mock('./artist-prefs.svelte', () => ({
  artistTaste: {
    get prefs() {
      return h.prefs
    },
    set: () => {},
    dropArtists: (keys: string[]) => void h.dropped.push([...keys]),
  },
}))

import { tasteAuto } from './taste-auto.svelte'

const art = (key: string, plays: number) => ({ key, name: key, plays, recent: 0, liked: 0, skips: 0, covers: [] })

beforeEach(() => {
  h.prefs = {}
  h.calls = 0
  h.dropped = []
})

describe('tasteAuto', () => {
  it('история меньше 10 прослушиваний — фильтра нет (лента новинок как раньше)', async () => {
    h.sources = { artists: [art('a', 3)], edges: [] }
    expect(await tasteAuto.releaseFilter()).toBeNull()
  })

  it('оттенки ≥ 2 % — в allow, «Реже» — в block; данные перечитываются каждый раз', async () => {
    h.sources = { artists: [art('big', 98), art('tiny', 1), art('once', 1)], edges: [] }
    h.prefs = { tiny: { name: 'tiny', level: 'less' } }
    const f = await tasteAuto.releaseFilter()
    expect(f?.allow).toEqual(['big'])
    expect(f?.block).toEqual(['tiny'])
    await tasteAuto.releaseFilter()
    expect(h.calls).toBe(2)
  })

  it('«Нет» на оттенке пишет всем и убирает их из «Далее»', async () => {
    h.sources = { artists: [art('a', 50), art('b', 40)], edges: [{ a: 'a', b: 'b', w: 1 }] }
    await tasteAuto.load()
    const shade = tasteAuto.view.shades[0]
    tasteAuto.setShade(shade, 'never')
    expect(Object.values(h.prefs).map((p) => p.level)).toEqual(['never', 'never'])
    expect(h.dropped).toEqual([['a', 'b']])
  })
})
