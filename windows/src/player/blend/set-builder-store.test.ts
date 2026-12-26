import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { ListTrack } from '../../lib/api'
import { accountScopeChanged } from '../../lib/library-scope'

const fixture = vi.hoisted(() => ({
  quota: false, intent: 0, stamp: 'guest-1',
  playlist: vi.fn<() => Promise<{ id: string; tracks: ListTrack[] }>>(),
  request: vi.fn(async () => null), play: vi.fn(), save: vi.fn(), write: vi.fn(), show: vi.fn(),
  missing: new Set<string>(),
}))
vi.mock('../../lib/api', () => ({ api: { playlist: fixture.playlist } }))
vi.mock('../../lib/my-subscription.svelte', () => ({
  myQuotasOn: () => fixture.quota, mySubscription: () => ({ enforced: false }), deepReason: () => '',
}))
vi.mock('../../lib/remote-flags.svelte', () => ({ remoteFlags: { off: () => false } }))
vi.mock('../../lib/settings.svelte', () => ({ settings: { set: fixture.write } }))
vi.mock('../../lib/toast.svelte', () => ({ toast: { show: fixture.show } }))
vi.mock('../../lib/i18n.svelte', () => ({ t: (key: string) => key }))
vi.mock('../../lib/offline.svelte', () => ({
  offline: { onChange: vi.fn(), allows: (tr: ListTrack) => !fixture.missing.has(tr.item_id) },
}))
vi.mock('../../lib/save-mine.svelte', () => ({ saveToMine: fixture.save, importStamp: () => fixture.stamp }))
vi.mock('../player.svelte', () => ({ player: { playList: fixture.play, shuffle: false, get intentGeneration() { return fixture.intent } } }))
vi.mock('../tempo.svelte', () => ({ tempo: {} }))
vi.mock('./analyze.svelte', () => ({ blendAnalysis: { request: fixture.request, cancel: vi.fn() } }))
vi.mock('./player-host', () => ({ currentBlendSettings: vi.fn(), ownSound: vi.fn() }))
vi.mock('./pair-notes.svelte', () => ({ pairNotes: {} }))

const { setBuilder } = await import('./set-builder.svelte')
const id = 'fixture'
const tracks = Array.from({ length: 2000 }, (_, i) => ({
  ref: 'sc:1', item_id: 'item-' + (i + 1), title: String(i + 1), artist: 'Синтетика',
  available: true, duration_ms: 180_000,
} as ListTrack))
const selected = [tracks[500], tracks[499], tracks[0]]

beforeEach(() => {
  setBuilder.close()
  vi.clearAllMocks()
  fixture.missing.clear()
  fixture.stamp = 'guest-1'
  fixture.quota = true
  fixture.playlist.mockResolvedValue({ id, tracks })
})

async function start(list: ListTrack[], playlist?: string) {
  await setBuilder.start(list, 'Выбранное', playlist)
  await vi.waitFor(() => expect(setBuilder.analyzing).toBe(false))
}

describe('G03 · проверка вхождений в сборщике', () => {
  it('передаёт в запись копии с повторами сессию, при которой открыт сет', async () => {
    await start(selected)
    await setBuilder.save()
    expect(fixture.save).toHaveBeenCalledWith(expect.objectContaining({ tracks: selected, scopeToken: 'guest-1' }))
  })

  it.each(['', 'account-2'])('отказывает до записи при потере подтверждения профиля %s', async stamp => {
    await start(selected.slice(1), id)
    const pending = setBuilder.save()
    fixture.stamp = stamp
    await pending
    expect(fixture.save).not.toHaveBeenCalled()
    expect(setBuilder.notice).toContain('Аккаунт')
  })

  it('считает ранг до сортировки и выбора, 501-я доступна после удаления первой', async () => {
    await start(selected, id)
    expect(setBuilder.ordered()).toEqual(selected.slice(1))
    expect(setBuilder.excluded).toBe(1)
    expect(fixture.request).toHaveBeenCalledTimes(1)
    fixture.playlist.mockResolvedValue({ id, tracks: tracks.slice(1) })
    await start(selected, id)
    expect(setBuilder.ordered()).toEqual(selected.slice(0, 2))
    await setBuilder.play()
    expect(fixture.play.mock.calls[0][0]).toEqual(selected.slice(0, 2))
    expect(fixture.playlist).toHaveBeenCalledTimes(3)
    expect(fixture.write).toHaveBeenCalledWith('audio.blend', true)
  })

  it('не ограничивает запись в другом источнике и при выключенных квотах', async () => {
    await start(selected)
    expect(setBuilder.ordered()).toEqual(selected)
    fixture.quota = false
    await start(selected, id)
    expect(setBuilder.ordered()).toEqual(selected)
    expect(fixture.playlist).not.toHaveBeenCalled()
  })

  it.each(['play', 'save'] as const)('проверяет актуальный порядок перед %s и сохраняет черновик', async action => {
    await start(selected, id)
    setBuilder.toggle('0')
    fixture.playlist.mockResolvedValue({ id, tracks: [tracks[500], ...tracks.slice(0, 500)] })
    await setBuilder[action]()
    expect(setBuilder.notice).toContain('Порядок')
    expect(setBuilder.ordered()).toEqual(selected.slice(1))
    expect(setBuilder.pins.has('0')).toBe(true)
    expect(fixture.write).not.toHaveBeenCalled()
    expect(fixture.play).not.toHaveBeenCalled()
    expect(fixture.save).not.toHaveBeenCalled()
  })

  it('не анализирует недоступную или заменённую строку при общем ref', async () => {
    await start([tracks[500], { ...tracks[0], ref: 'sc:2' }], id)
    expect(setBuilder.open).toBeNull()
    expect(fixture.show).toHaveBeenCalledWith('За лимитом этого плейлиста')
    expect(fixture.request).not.toHaveBeenCalled()
  })

  it('при утрате сети не сдвигает закреплённый трек и не запускает очередь', async () => {
    await start(selected)
    setBuilder.toggle('2')
    fixture.missing.add(tracks[499].item_id)
    await setBuilder.play()
    expect(fixture.play).not.toHaveBeenCalled()
    expect(fixture.write).not.toHaveBeenCalled()
    expect(setBuilder.notice).toContain('доступны')
    expect(setBuilder.pins.has('2')).toBe(true)
  })

  it('не подменяет более позднее ручное действие после асинхронной проверки', async () => {
    await start(selected, id)
    setBuilder.toggle('0')
    const pending = setBuilder.play()
    fixture.intent++
    await pending
    expect(fixture.play).not.toHaveBeenCalled()
    expect(fixture.write).not.toHaveBeenCalled()
    expect(setBuilder.pins.has('0')).toBe(true)
    expect(setBuilder.validating).toBe(false)
  })

  it('ошибка чтения и поздняя проверка после смены аккаунта не запускают старый сет', async () => {
    await start(selected, id)
    setBuilder.toggle('0')
    fixture.playlist.mockRejectedValueOnce(new Error('fixture'))
    await setBuilder.play()
    expect(setBuilder.notice).toContain('Не удалось проверить')
    let finish!: (playlist: { id: string; tracks: ListTrack[] }) => void
    fixture.playlist.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    const pending = setBuilder.play()
    expect(setBuilder.validating).toBe(true)
    await setBuilder.save()
    setBuilder.toggle('1')
    expect(setBuilder.pins.size).toBe(1)
    accountScopeChanged(true)
    accountScopeChanged(true)
    await start([tracks[10]])
    finish({ id, tracks })
    await pending
    expect(fixture.play).not.toHaveBeenCalled()
    expect(fixture.save).not.toHaveBeenCalled()
    expect(setBuilder.pins.size).toBe(0)
    expect(setBuilder.ordered()).toEqual([tracks[10]])
  })
})
