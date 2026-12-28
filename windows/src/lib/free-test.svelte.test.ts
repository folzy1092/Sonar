// Режим «Тестировать как бесплатный пользователь» целиком: включение только Dev, сброс при смене аккаунта / потере Dev /
// неверной подписи, обратимость, реальный запрет действий (плейлист, перенос) и сохранность данных и настроек звука.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { ServerSubscription } from './subscription'

const deps = vi.hoisted(() => ({
  account: { user: null as null | { id: string; subscription: import('./subscription').ServerSubscription | null } },
  api: {
    createPlaylist: vi.fn(async (name: string) => ({ id: 'new', name })),
    importLink: vi.fn(async () => {
      const tracks = Array.from({ length: 2500 }, (_, i) => ({ ref: `sc:${i}` }))
      return {
        head: { service: 'ym', source: 'ympl:1', title: 'X', total: tracks.length, owner: '', album: false, cover_url: null },
        tracks,
        steps: tracks.map((track, index) => ({ index, status: 'found', track })),
      }
    }),
    importPreview: vi.fn(async (_source: string, tracks: unknown[]) => ({ stamp: 'new', playlist: null, added: tracks.map((_, i) => i) })),
    importCreate: vi.fn(async (name: string, _source: string, _tracks: unknown[]) => ({ id: 'imp', name })),
    setLike: vi.fn(async () => {}),
    playlists: vi.fn(async () => [] as unknown[]),
  },
  toast: { show: vi.fn() },
}))

vi.mock('./subscription-signature', () => ({
  verifiedSubscription: (_id: string, sub: ServerSubscription | null | undefined) =>
    sub && sub.sig === 'ok' ? sub : { deep: false, plan: null, until: null, via: null, limits: true },
}))
vi.mock('./settings.svelte', () => ({ settings: { verifiedProfileStamp: () => 'guest', get: () => 'ru', set: vi.fn() } }))
vi.mock('./account.svelte', () => ({ account: deps.account }))
vi.mock('./api', () => ({
  api: deps.api,
  errorText: (e: unknown) => String(e),
  onImportProgress: () => ({ ready: Promise.resolve(), off: () => {} }),
}))
vi.mock('./toast.svelte', () => ({ toast: deps.toast }))
vi.mock('./downloads.svelte', () => ({ downloads: { fillLiked: vi.fn() } }))
vi.mock('../app/router.svelte', () => ({ router: { go: vi.fn() } }))

const { freeTest } = await import('./free-test.svelte')
const my = await import('./my-subscription.svelte')
const { library } = await import('./library.svelte')
const { importJob } = await import('./import.svelte')
const { deepLocked, FREE_LIMITS, gatedReverb, gatedSpace } = await import('./subscription')

const srv = (o: Partial<ServerSubscription>): ServerSubscription => ({ deep: false, plan: null, until: null, via: null, limits: false, dev: false, iat: 1, sig: 'ok', ...o })
const DEV_PAID = srv({ dev: true, deep: true, plan: 'echo', until: 4_000_000_000_000, via: 'own', limits: true })
const DEV_NO_PAY = srv({ dev: true, limits: false })

function login(id: string, subscription: ServerSubscription | null) {
  deps.account.user = { id, subscription }
  freeTest.sync(deps.account.user) // как `account.apply`
}

beforeEach(() => {
  freeTest.disable()
  importJob.reset()
  deps.api.importLink.mockClear()
  deps.account.user = null
  library.playlists = []
  library.liked = new Set()
  library.ready = true
  deps.api.setLike.mockClear()
  deps.toast.show.mockClear()
  deps.api.createPlaylist.mockClear()
  deps.api.importPreview.mockClear()
  deps.api.importCreate.mockClear()
})

describe('включение', () => {
  it('по умолчанию выключен; Dev без оплаты и с оплатой — может, Free / Deep / место / неверная подпись — нет', () => {
    login('dev', DEV_NO_PAY)
    expect(my.testFreeOn()).toBe(false)
    expect(my.testFreeAvailable()).toBe(true)
    login('dev', DEV_PAID)
    expect(my.testFreeAvailable()).toBe(true)
    for (const sub of [srv({ limits: true }), srv({ deep: true, plan: 'ping', via: 'own' }), srv({ deep: true, via: 'seat' }), srv({ dev: true, sig: 'forged' })]) {
      login('x', sub)
      expect(my.testFreeAvailable()).toBe(false)
      my.setTestFree(true)
      expect(my.testFreeOn()).toBe(false)
      expect(deepLocked(my.mySubscription())).toBe(deepLocked(my.myRealSubscription()))
    }
    deps.account.user = null
    expect(my.testFreeAvailable()).toBe(false) // гость
  })

  it('Dev без оплаты (limits=false): тест включает замки, выход возвращает настоящие права', () => {
    login('dev', DEV_NO_PAY)
    expect(deepLocked(my.mySubscription())).toBe(false)
    my.setTestFree(true)
    expect(my.testFreeOn()).toBe(true)
    expect(my.mySubscription()).toMatchObject({ tier: 'free', deep: false, enforced: true })
    expect(my.myAccessBasis()).toBe('test-free')
    // настоящие права, значок и инструменты разработчика — как были; покупку не предлагаем (оплата выключена)
    expect(my.myRealSubscription().tier).toBe('dev')
    expect(my.amDev()).toBe(true)
    expect(my.myPaymentsOpen()).toBe(false)
    my.setTestFree(false)
    expect(my.mySubscription().tier).toBe('dev')
    expect(my.myAccessBasis()).toBe('dev')
  })

  it('Dev с настоящей Deep: в тесте — Free, оплата видна как оплата', () => {
    login('dev', DEV_PAID)
    my.setTestFree(true)
    expect(deepLocked(my.mySubscription())).toBe(true)
    expect(my.myPaidSubscription()).toMatchObject({ tier: 'deep', plan: 'echo' })
    expect(my.myPaymentsOpen()).toBe(true)
  })
})

describe('сброс', () => {
  it('выход, другой аккаунт, `/me` без dev, неверная подпись — выключают; тот же Dev после обновления — нет', () => {
    login('dev', DEV_NO_PAY)
    my.setTestFree(true)
    login('dev', { ...DEV_NO_PAY, iat: 2 }) // обычное обновление /me
    expect(my.testFreeOn()).toBe(true)

    login('dev', srv({ limits: false })) // потеряли dev
    expect(freeTest.owner).toBeNull()
    login('dev', DEV_NO_PAY) // dev вернулся — режим сам не включается
    expect(my.testFreeOn()).toBe(false)

    my.setTestFree(true)
    login('dev', { ...DEV_NO_PAY, sig: 'forged' })
    expect(freeTest.owner).toBeNull()

    login('dev', DEV_NO_PAY)
    my.setTestFree(true)
    login('other', srv({ dev: true }))
    expect(freeTest.owner).toBeNull()

    login('dev', DEV_NO_PAY)
    my.setTestFree(true)
    deps.account.user = null
    freeTest.sync(null) // выход (`account.dropLocal`)
    login('dev', DEV_NO_PAY)
    expect(my.testFreeOn()).toBe(false)
  })

  it('режим не пишется ни в localStorage, ни в настройки', async () => {
    const { settings } = await import('./settings.svelte')
    login('dev', DEV_NO_PAY)
    my.setTestFree(true)
    my.setTestFree(false)
    expect(settings.set).not.toHaveBeenCalled()
    expect(globalThis.localStorage?.length ?? 0).toBe(0)
  })
})

describe('действия реально закрыты, данные целы', () => {
  const lists = (n: number) => Array.from({ length: n }, (_, i) => ({ id: `p${i}`, name: `P${i}` })) as never[]

  it('плейлист сверх предела: в тесте не создаётся (причина в тосте), имеющиеся 7 не трогаются; после выхода — создаётся', async () => {
    login('dev', DEV_NO_PAY)
    library.playlists = lists(7)
    my.setTestFree(true)
    expect(await library.createPlaylist('восьмой')).toBeNull()
    expect(deps.api.createPlaylist).not.toHaveBeenCalled()
    expect(deps.toast.show.mock.calls[0][0]).toContain('Режим тестирования Free')
    expect(deps.toast.show.mock.calls[0][0]).toContain('ещё не включён')
    expect(library.playlists).toHaveLength(7)
    my.setTestFree(false)
    expect(await library.createPlaylist('восьмой')).toMatchObject({ name: 'восьмой' })
    expect(deps.api.createPlaylist).toHaveBeenCalledTimes(1)
  })

  it('настоящий Free при включённой оплате: плейлисты сверх 5 создаются, перенос целиком — пределы ждут решения владельца', async () => {
    login('free', srv({ limits: true }))
    library.playlists = lists(7)
    expect(await library.createPlaylist('восьмой')).toMatchObject({ name: 'восьмой' })
    await importJob.start('ympl:1')
    await importJob.create('X')
    expect(deps.api.importCreate.mock.calls[0][2]).toHaveLength(2500)
    expect(importJob.capped).toBeNull()
  })

  it('пятый плейлист в тесте можно — бесплатное остаётся бесплатным', async () => {
    login('dev', DEV_NO_PAY)
    library.playlists = lists(FREE_LIMITS.playlists - 1)
    my.setTestFree(true)
    expect(library.roomForPlaylist()).toBe(true)
  })

  it('Тест Free. Из 2500 проверяются 2000, новый список вмещает 500. Весь черновик сохранён', async () => {
    login('dev', DEV_NO_PAY)
    await importJob.start('ympl:1')
    my.setTestFree(true)
    await importJob.preview()
    expect(deps.api.importPreview.mock.calls[0][1]).toHaveLength(FREE_LIMITS.import_tracks)
    expect(importJob.reviewIssue).toContain('500')
    await expect(importJob.create('X')).resolves.toBeNull()
    expect(deps.api.importCreate).not.toHaveBeenCalled()
    expect(importJob.state.tracks).toHaveLength(2500)
    my.setTestFree(false)
    // Граница изменилась. Сначала надо показать все проверяемые вхождения.
    await expect(importJob.create('X')).rejects.toThrow('Проверь список')
    expect(deps.api.importCreate).not.toHaveBeenCalled()
    await importJob.preview()
    expect(importJob.reviewIssue).toBeNull()
    await importJob.create('X')
    expect(deps.api.importCreate.mock.calls[0][2]).toHaveLength(2500)
    expect(importJob.capped).toBeNull()
    // После успешного сохранения повторный вызов не дублирует список.
    await expect(importJob.create('X')).resolves.toBeNull()
    expect(deps.api.importCreate).toHaveBeenCalledTimes(1)
    await importJob.start('ympl:1', true)
    expect(deps.api.importLink).toHaveBeenCalledTimes(2)
    await importJob.create('X')
    expect(deps.api.importCreate).toHaveBeenCalledTimes(2)
    expect(deps.api.importCreate.mock.calls[1][2]).toHaveLength(2500)
  })

  it('реверб и пространство в тесте не звучат, а сохранённые значения не меняются и возвращаются на выходе', () => {
    login('dev', DEV_NO_PAY)
    const saved = { reverbOn: true, space: 8 }
    my.setTestFree(true)
    expect(gatedReverb(saved.reverbOn, my.mySubscription())).toBe(false)
    expect(gatedSpace(saved.space, my.mySubscription())).toBe(0)
    expect(saved).toEqual({ reverbOn: true, space: 8 })
    my.setTestFree(false)
    expect(gatedReverb(saved.reverbOn, my.mySubscription())).toBe(true)
    expect(gatedSpace(saved.space, my.mySubscription())).toBe(8)
  })
})

it('SVC-02, T14. Любимые в Тесте Free независимы от альбомов, исполнителей и списков', async () => {
  const track = (n: number) => ({ref:'sc:' + n}) as import('./api').Track
  login('dev', DEV_NO_PAY)
  my.setTestFree(true)
  library.liked = new Set(['sca:1','scalb:1',...Array.from({length:499}, (_, i) => track(i).ref)])
  await library.toggleLike(track(499))
  expect(library.isLiked('sc:499')).toBe(true)
  await library.toggleLike(track(500))
  expect(library.isLiked('sc:500')).toBe(false)
  expect(deps.api.setLike).toHaveBeenCalledTimes(1)
  expect(deps.toast.show).toHaveBeenCalledWith(expect.stringContaining('500'))
  await library.toggleLike(track(499))
  expect(await library.likeAll([track(499),track(500)])).toBeNull()
  expect(library.isLiked('sc:499')).toBe(false)
  expect(await library.likeAll([track(499),track(499)])).toBe(1)
  my.setTestFree(false)
  await library.toggleLike(track(500))
  expect(library.isLiked('sc:500')).toBe(true)
  my.setTestFree(true)
  await library.toggleLike(track(501))
  expect(library.isLiked('sc:501')).toBe(false)
  await library.toggleLike(track(0))
  expect(library.isLiked('sc:0')).toBe(false)
  expect(library.isLiked('sc:500')).toBe(true)
})
