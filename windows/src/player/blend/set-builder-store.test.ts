import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { ListTrack } from '../../lib/api'
import { accountScopeChanged } from '../../lib/library-scope'

const fixture = vi.hoisted(() => ({
  offline: false, files: vi.fn(), candidates: vi.fn(),
  sound: vi.fn(), crossfade: 6,
  quota: false, intent: 0, stamp: 'guest-1',
  playlist: vi.fn<() => Promise<{ id: string; tracks: ListTrack[] }>>(),
  request: vi.fn(async () => null), play: vi.fn(), save: vi.fn(), write: vi.fn(), show: vi.fn(),
  missing: new Set<string>(),
}))
vi.mock('../../lib/api', () => ({ api: {
  trackSoundRefs: async () => ['sc:1'], trackSound: fixture.sound,
  playlist: fixture.playlist, offlineSetFiles: fixture.files, offlineSetCandidates: fixture.candidates,
} }))
vi.mock('../../lib/my-subscription.svelte', () => ({
  myQuotasOn: () => fixture.quota, mySubscription: () => ({ enforced: false }), deepReason: () => '',
}))
vi.mock('../../lib/remote-flags.svelte', () => ({ remoteFlags: { off: () => false } }))
vi.mock('../../lib/settings.svelte', () => ({ settings: { get: () => fixture.crossfade, set: fixture.write } }))
vi.mock('../../lib/toast.svelte', () => ({ toast: { show: fixture.show } }))
vi.mock('../../lib/i18n.svelte', () => ({ t: (key: string) => key }))
vi.mock('../../lib/offline.svelte', () => ({
  offline: { get on() { return fixture.offline }, onChange: vi.fn(), allows: (tr: ListTrack) => !fixture.missing.has(tr.item_id) },
}))
vi.mock('../../lib/save-mine.svelte', () => ({ saveToMine: fixture.save, importStamp: () => fixture.stamp }))
vi.mock('../player.svelte', () => ({ player: { playList: fixture.play, shuffle: false, blendVocalsOf: () => null, get intentGeneration() { return fixture.intent } } }))
vi.mock('../tempo.svelte', () => ({ tempo: { keep: true } }))
vi.mock('./analyze.svelte', () => ({ blendAnalysis: { request: fixture.request, cancel: vi.fn() } }))
vi.mock('./player-host', () => ({ currentBlendSettings: () => ({ type: 'auto' }), ownSound: (s: unknown) => s ?? { rate: 1, linked: false } }))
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
  fixture.crossfade = 6
  fixture.sound.mockResolvedValue({ rate: 2, linked: false })
  fixture.offline = false
  fixture.quota = true
  fixture.playlist.mockResolvedValue({ id, tracks })
})

async function start(list: ListTrack[], playlist?: string) {
  await setBuilder.start(list, 'Выбранное', playlist)
  await vi.waitFor(() => expect(setBuilder.analyzing || setBuilder.busy).toBe(false))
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
    await vi.waitFor(() => expect(fixture.playlist).toHaveBeenCalledTimes(3))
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

describe('G05 · офлайн проверяет каждое вхождение', () => {
  const alt = { ...tracks[6], ref: 'ym:7' }
  const adjacent = [tracks[1], { ...tracks[2], ref: 'sc:3' }, tracks[3]]
  const files = (refs: string[]) => refs.map(r => r === 'sc:3' ? null : { file: r === alt.ref ? 1 : 0, bytes: 1000, direct: true, stamp: 'file-1', identity: r === 'local:tail' || r === alt.ref ? 'b' : 'a', duration_ms: 180_000 })
  beforeEach(() => {
    fixture.files.mockImplementation(async (refs: string[]) => files(refs))
    fixture.candidates.mockResolvedValue({ rows: [{ track: alt, analysis: null }], next: null })
    fixture.playlist.mockResolvedValue({ id, tracks: adjacent })
  })

  it('заменяет и возвращает одну позицию, сохраняет гостевую копию после перепроверки исходных мест', async () => {
    await start(adjacent, id)
    setBuilder.toggle('0')
    await setBuilder.checkFiles(true)
    expect(setBuilder.report).toMatchObject({ total: 3, ready: 2, bytes: 1000, analyzed: 0, offer: { slot:'1', track:alt } })
    expect(fixture.candidates).toHaveBeenCalledWith(180000, ['sc:1', 'sc:3'], 0, 'guest-1')
    await setBuilder.changeFile()
    await vi.waitFor(() => expect(setBuilder.checking || setBuilder.busy).toBe(false))
    expect(setBuilder.report).toMatchObject({ total: 3, ready: 3, bytes: 2000 })
    expect(setBuilder.ordered()).toEqual([adjacent[0], alt, adjacent[2]])
    expect(setBuilder.open?.tracks).toEqual(adjacent)
    expect(setBuilder.pins.has('0')).toBe(true)
    expect(fixture.play).not.toHaveBeenCalled()
    await setBuilder.save()
    expect(fixture.save).toHaveBeenCalledWith(expect.objectContaining({ tracks: [adjacent[0], alt, adjacent[2]] }))
    await setBuilder.changeFile(true)
    await vi.waitFor(() => expect(setBuilder.checking || setBuilder.busy).toBe(false))
    expect(setBuilder.ordered()).toEqual(adjacent)
    expect(setBuilder.report?.ready).toBe(2)
  })

  it('не заменяет закрепление и не предлагает кандидата при двух пропусках', async () => {
    await start(adjacent)
    setBuilder.toggle('1')
    await setBuilder.checkFiles(true)
    expect(setBuilder.report?.offer).toBeUndefined()
    expect(fixture.candidates).not.toHaveBeenCalled()
    fixture.files.mockResolvedValueOnce([null, null, null])
    setBuilder.toggle('1')
    await vi.waitFor(() => expect(setBuilder.report?.ready).toBe(0))
    expect(fixture.candidates).not.toHaveBeenCalled()
  })

  it('сохраняет черновик, если после предложения пропал ещё один участник сета', async () => {
    await start(adjacent)
    await setBuilder.checkFiles(true)
    expect(setBuilder.report?.offer?.slot).toBe('1')
    fixture.files.mockResolvedValueOnce([files(['sc:1'])[0], null, null, files([alt.ref])[0]])
    await setBuilder.changeFile()
    expect(setBuilder.ordered()).toEqual(adjacent)
    expect(setBuilder.swap).toBeNull()
    expect(setBuilder.report).toBeNull()
    expect(setBuilder.notice).toContain('Проверь файлы')
    expect(fixture.play).not.toHaveBeenCalled()
    expect(fixture.write).not.toHaveBeenCalled()
  })

  it('повторно смотрит файл замены, пропавший после проверки', async () => {
    await start(adjacent)
    await setBuilder.checkFiles(true)
    fixture.files.mockResolvedValueOnce([files(['sc:1'])[0],null,files(['sc:1'])[0],null])
    await setBuilder.changeFile()
    expect(setBuilder.ordered()).toEqual(adjacent)
    expect(setBuilder.notice).toContain('Проверь файлы')
    expect(setBuilder.report).toBeNull()
  })

  it('не запускает очередь с дырой в офлайне даже без закреплений', async () => {
    fixture.offline = true
    await start(adjacent)
    await vi.waitFor(() => expect(setBuilder.report?.ready).toBe(2))
    await setBuilder.play()
    expect(fixture.play).not.toHaveBeenCalled()
    expect(fixture.write).not.toHaveBeenCalled()
    expect(setBuilder.ordered()).toEqual(adjacent)
  })

  it('не берёт замену из хвоста за сотой записью и не анализирует его', async () => {
    const long = [...adjacent, ...tracks.slice(4,101), alt]
    await start(long)
    await setBuilder.checkFiles(true)
    expect(setBuilder.total).toBe(100)
    expect(fixture.request).toHaveBeenCalledTimes(2)
    expect(setBuilder.report?.offer).toBeUndefined()
  })

  it('сверяет физическую копию в хвосте за сотой позицией без новых анализов', async () => {
    const tail = { ...tracks[101], ref: 'local:tail' }
    const long = [...adjacent, ...tracks.slice(4,101), tail]
    await start(long)
    await setBuilder.checkFiles(true)
    expect(setBuilder.report?.offer).toBeUndefined()
    expect(fixture.request).toHaveBeenCalledTimes(2)
  })

  it.each([{ bytes: 2000 }, { direct: false }, { stamp: 'file-2' }, { duration_ms: 400_000 }])(
    'устаревшая замена %j отклоняется при применении и при старте даже с сетью', async diff => {
      await start(adjacent)
      await setBuilder.checkFiles(true)
      const altered = async (refs: string[]) => files(refs).map((f,i) => refs[i] === alt.ref ? { ...f, ...diff } : f)
      fixture.files.mockImplementationOnce(altered)
      await setBuilder.changeFile()
      expect(setBuilder.ordered()).toEqual(adjacent)
      expect(setBuilder.notice).toContain('Проверь файлы')
      await setBuilder.checkFiles(true)
      await setBuilder.changeFile()
      await vi.waitFor(() => expect(setBuilder.report?.ready).toBe(3))
      fixture.files.mockImplementationOnce(altered)
      await setBuilder.play()
      expect(fixture.play).not.toHaveBeenCalled()
      expect(setBuilder.notice).toContain('Проверь файлы')
      expect(setBuilder.ordered()[1]).toEqual(alt)
    },
  )

  it('подключённый заново диск оживляет только проверенную копию в очереди', async () => {
    fixture.offline = true
    const stored = { ...tracks[10], ref: 'local:restored', available: false }
    await start([stored, tracks[1]])
    await vi.waitFor(() => expect(setBuilder.report?.ready).toBe(2))
    await setBuilder.play()
    expect(fixture.files).toHaveBeenCalledTimes(2)
    expect(fixture.play.mock.calls[0][0]).toEqual([{ ...stored, available: true }, tracks[1]])
    expect(stored.available).toBe(false)
  })

  it('сбрасывает проверку при позднем ответе и входе A → B → A', async () => {
    await start(adjacent)
    let finish!: (v: unknown[]) => void
    fixture.files.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    const pending = setBuilder.checkFiles(true)
    accountScopeChanged(true)
    accountScopeChanged(true)
    await start([tracks[8],tracks[9]])
    finish(files(adjacent.map(t => t.ref)))
    await pending
    expect(fixture.candidates).not.toHaveBeenCalled()
    expect(setBuilder.report).toBeNull()
    expect(setBuilder.checking).toBe(false)
    expect(setBuilder.ordered()).toEqual([tracks[8],tracks[9]])
  })
})

describe('G01 · повторная проверка времени перед запуском', () => {
  const items = tracks.slice(0, 10).map((track, i) => ({ ...track, ref: 'sc:' + (i + 1) }))
  async function prepared() {
    await start(items)
    setBuilder.select(20)
    await vi.waitFor(() => expect(setBuilder.timed?.durationMs).toBe(1_134_000))
    expect(setBuilder.rows).toHaveLength(7)
  }

  it('при смене скорости с 2× на 0,5× меняет прогноз, запускает только после повторного выбора', async () => {
    await prepared()
    fixture.sound.mockResolvedValue({ rate: .5, linked: false })
    await setBuilder.play()
    await vi.waitFor(() => expect(setBuilder.timed?.durationMs).toBe(1_056_000))
    expect(setBuilder.rows).toHaveLength(5)
    expect(setBuilder.notice).toContain('длительность')
    expect(fixture.play).not.toHaveBeenCalled()
    expect(fixture.write).not.toHaveBeenCalled()
    await setBuilder.play()
    expect(fixture.play.mock.calls[0][0]).toEqual(items.slice(0, 5))
    expect(fixture.write).toHaveBeenCalledExactlyOnceWith('audio.blend', true)
  })

  it('проверяет запасное перекрытие, даже если скорость не менялась', async () => {
    await prepared()
    fixture.crossfade = 3
    await setBuilder.play()
    await vi.waitFor(() => expect(setBuilder.timed?.durationMs).toBe(1_152_000))
    expect(setBuilder.timed?.overlapMs).toBe(18_000)
    expect(fixture.play).not.toHaveBeenCalled()
  })

  it('не сдвигает закреплённое место, если по новому прогнозу оно не помещается', async () => {
    await prepared()
    setBuilder.toggle('6')
    fixture.sound.mockResolvedValue({ rate: .5, linked: false })
    await setBuilder.play()
    await vi.waitFor(() => expect(setBuilder.notice).toContain('Закреплённые'))
    expect(setBuilder.rows[6].track).toEqual(items[6])
    expect(setBuilder.pins.has('6')).toBe(true)
    expect(fixture.play).not.toHaveBeenCalled()
    expect(fixture.write).not.toHaveBeenCalled()
  })

  it('поздняя смена профиля без уведомления не запускает чужую очередь', async () => {
    await prepared()
    fixture.sound.mockImplementationOnce(() => { fixture.stamp = 'guest-2'; return null })
    await setBuilder.play()
    expect(setBuilder.notice).toContain('Аккаунт')
    expect(fixture.play).not.toHaveBeenCalled()
    expect(fixture.write).not.toHaveBeenCalled()
  })

  it('при ошибке чтения или смене сессии сохраняет очередь', async () => {
    await prepared()
    fixture.sound.mockRejectedValueOnce(new Error())
    await setBuilder.play()
    expect(setBuilder.notice).toContain('скорость')
    expect(setBuilder.rows).toHaveLength(7)
    fixture.sound.mockImplementationOnce(() => { accountScopeChanged(true); return null })
    await setBuilder.play()
    expect(setBuilder.open).toBeNull()
    expect(fixture.play).not.toHaveBeenCalled()
    expect(fixture.write).not.toHaveBeenCalled()
  })
})
