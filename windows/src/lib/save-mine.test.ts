import { beforeEach, describe, expect, it, vi } from 'vitest'

// «В мои плейлисты» (COMMUNITY Э10): ветка «уже сохраняли / нет» — второе нажатие не плодит копию молча
const h = vi.hoisted(() => ({
  playlists: [] as { id: string; name: string; source_ref: string | null }[],
  created: [] as { name: string; source: string | null }[],
  toasts: [] as { text: string; action: string | null; second: string | null }[],
  /** Предел своих плейлистов (Sonar Deep / тест Free) — `library.roomForPlaylist`. */
  room: true,
}))
vi.mock('./api', () => ({
  errorText: (e: unknown) => String(e),
  api: {
    importCreate: async (name: string, source: string) => {
      const p = { id: `pl_${h.created.length}`, name, source_ref: source }
      h.created.push({ name, source })
      h.playlists.push(p)
      return p
    },
    createPlaylist: async (name: string) => {
      const p = { id: `pl_${h.created.length}`, name, source_ref: null }
      h.created.push({ name, source: null })
      h.playlists.push(p)
      return p
    },
  },
}))
vi.mock('./settings.svelte', () => ({ settings: { verifiedProfileStamp: () => 'guest' } }))
vi.mock('./library.svelte', () => ({
  library: {
    get playlists() {
      return h.playlists
    },
    applyPlaylistReceipt: () => {},
    refreshPlaylists: async () => true,
    roomForPlaylist: () => h.room,
  },
}))
vi.mock('./toast.svelte', () => ({
  toast: {
    show: (text: string, _ms: number, action: { label: string } | null = null, second: { label: string } | null = null) =>
      void h.toasts.push({ text, action: action?.label ?? null, second: second?.label ?? null }),
  },
}))
vi.mock('./i18n.svelte', () => ({ t: (s: string) => s, lang: () => 'ru' }))
vi.mock('../app/router.svelte', () => ({ router: { go: () => {} } }))
vi.mock('../player/player.svelte', () => ({ player: { tracks: [], order: [], context: null, contextTitle: null } }))

import { saveToMine } from './save-mine.svelte'

const tracks = [{ ref: 'sc:1' }] as never[]

beforeEach(() => {
  h.playlists.length = 0
  h.created.length = 0
  h.toasts.length = 0
  h.room = true
})

describe('saveToMine', () => {
  it('источник сохраняется один раз, второй — тост с «Открыть» и «Ещё копия»', async () => {
    await saveToMine({ name: 'Ночь', tracks, source: 'scpl:1', scopeToken: 'guest' })
    await saveToMine({ name: 'Ночь', tracks, source: 'scpl:1', scopeToken: 'guest' })
    expect(h.created).toEqual([{ name: 'Ночь (копия)', source: 'scpl:1' }])
    expect(h.toasts.at(-1)).toEqual({ text: 'Уже в твоих плейлистах', action: 'Открыть', second: 'Ещё копия' })
  })

  it('без источника — каждый раз новая копия с номером', async () => {
    await saveToMine({ name: 'Ночь', tracks })
    await saveToMine({ name: 'Ночь', tracks })
    expect(h.created.map((c) => c.name)).toEqual(['Ночь (копия)', 'Ночь (копия 2)'])
    expect(h.toasts.at(-1)).toEqual({ text: 'Сохранено в мои плейлисты', action: 'Открыть', second: null })
  })

  it('нет места под плейлист (предел Free или тест Free) — копия не создаётся ни с источником, ни без', async () => {
    h.room = false
    expect(await saveToMine({ name: 'Ночь', tracks })).toBeNull()
    expect(await saveToMine({ name: 'Ночь', tracks, source: 'scpl:1', scopeToken: 'guest' })).toBeNull()
    expect(h.created).toEqual([])
  })
})
