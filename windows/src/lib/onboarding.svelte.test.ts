import { beforeEach, describe, expect, it, vi } from 'vitest'

const store = new Map<string, unknown>()
const fakeAccount = {
  signedIn: false,
  server: 'https://sonar.invalid',
  identityReady: true,
  reachable: true,
  firstSync: null as Promise<void> | null,
  register: vi.fn(async (_login: string, _password: string) => {}),
  onSignedOut: vi.fn((_cb: () => void) => () => {}),
}
const fakeOffline = { on: false }
const servicesStatus = vi.fn()

vi.mock('./account.svelte', () => ({ account: fakeAccount }))
vi.mock('./offline.svelte', () => ({ offline: fakeOffline }))
vi.mock('./settings.svelte', () => ({
  settings: {
    get: (key: string) => (store.has(key) ? store.get(key) : key === 'onboarding.tips' ? '[]' : false),
    set: (key: string, value: unknown) => void store.set(key, value),
  },
}))
vi.mock('./api', () => ({ api: { servicesStatus: () => servicesStatus() }, onServicesChanged: () => () => {} }))

const { onboarding, SYNC_WAIT_MS } = await import('./onboarding.svelte')
const { firstArtists } = await import('./first-artists.svelte')
const { ACCOUNT_SERVICES } = await import('./services')

const off = { connected: false, name: null, avatar_url: null }
const on = { connected: true, name: 'Тест', avatar_url: null }
const statusWith = (connected: string[]) => ({
  soundcloud: connected.includes('soundcloud') ? on : off,
  yandex: connected.includes('yandex') ? on : off,
  youtube: connected.includes('youtube') ? on : off,
  spotify: connected.includes('spotify') ? on : off,
})
const info = (key: string) => ACCOUNT_SERVICES.find((s) => s.key === key)!

beforeEach(() => {
  store.clear()
  onboarding.reset()
  fakeAccount.signedIn = false
  fakeAccount.server = 'https://sonar.invalid'
  fakeAccount.identityReady = true
  fakeAccount.reachable = true
  fakeAccount.firstSync = null
  fakeAccount.register.mockReset()
  fakeAccount.register.mockResolvedValue(undefined)
  fakeOffline.on = false
  servicesStatus.mockReset()
})

it('only an explicit skip dismisses the pending artist step; automatic tip completion does not', () => {
  const skip = vi.spyOn(firstArtists, 'skipForAccount').mockImplementation(() => {})
  try {
    onboarding.finish()
    expect(skip).not.toHaveBeenCalled()
    onboarding.finish(true)
    expect(skip).toHaveBeenCalledOnce()
  } finally { skip.mockRestore() }
})

describe('поток первого запуска: старт', () => {
  it('fresh guest stays at account step across pending health, failure, retry and explicit offline', () => {
    expect(onboarding.phase).toBe('account')
    expect(onboarding.screen).toBe('account')
    fakeAccount.reachable = false
    expect(onboarding.phase).toBe('account')
    fakeAccount.reachable = true
    expect(onboarding.phase).toBe('account')
    fakeOffline.on = true
    expect(onboarding.phase).toBe('none')
    expect(onboarding.screen).toBeNull()
    fakeOffline.on = false
    expect(onboarding.screen).toBe('account')
    fakeAccount.identityReady = false // local status has not been read; do not misclassify a restored session
    expect(onboarding.screen).toBeNull()
  })

  it('вошёл: пока статус сервисов не прочитан — загрузка, потом шаг 2, если сервисов нет', async () => {
    fakeAccount.signedIn = true
    expect(onboarding.phase).toBe('loading')
    servicesStatus.mockResolvedValue(statusWith([]))
    await onboarding.refresh()
    expect(onboarding.phase).toBe('service')
    expect(onboarding.screen).toBe('service')
    expect(onboarding.canContinue).toBe(false)
  })

  it('старый пользователь с сервисом поток не рисует: предложение подсказок оставлено Э3, done не ставится', async () => {
    fakeAccount.signedIn = true
    servicesStatus.mockResolvedValue(statusWith(['soundcloud']))
    await onboarding.refresh()
    expect(onboarding.phase).toBe('tipsOffer')
    expect(onboarding.screen).toBeNull()
    expect(onboarding.done).toBe(false)
  })

  it('пройдено на этом устройстве — поток не трогает', async () => {
    store.set('onboarding.done', true)
    fakeAccount.signedIn = true
    expect(onboarding.phase).toBe('none')
    servicesStatus.mockResolvedValue(statusWith([]))
    await onboarding.refresh()
    expect(onboarding.phase).toBe('none')
  })

  it('статус не прочитался: у старого пользователя ничего не показываем, у нового — шаг 2', async () => {
    fakeAccount.signedIn = true
    servicesStatus.mockRejectedValue(new Error('нет ответа'))
    await onboarding.refresh()
    expect(onboarding.phase).toBe('loading')
    await onboarding.register('anna', 'password1')
    await onboarding.refresh()
    expect(onboarding.phase).toBe('service')
  })
})

describe('поток первого запуска: шаг 2', () => {
  beforeEach(async () => {
    fakeAccount.signedIn = true
    servicesStatus.mockResolvedValue(statusWith([]))
    await onboarding.refresh()
  })

  it('подключили сервис: шаг не закрывается сам, «Дальше» становится доступно', () => {
    onboarding.update(info('yandex'), on)
    expect(onboarding.phase).toBe('service')
    expect(onboarding.canContinue).toBe(true)
    expect(onboarding.connected.map((s) => s.key)).toEqual(['yandex'])
  })

  it('«Дальше» без сервисов ничего не делает', () => {
    onboarding.next()
    expect(onboarding.phase).toBe('service')
  })

  it('вход пришёл с сервера (services-changed): сервис засчитан, шаг на месте', async () => {
    servicesStatus.mockResolvedValue(statusWith(['soundcloud', 'spotify']))
    await onboarding.refresh()
    expect(onboarding.phase).toBe('service')
    expect(onboarding.connected.map((s) => s.key)).toEqual(['soundcloud', 'spotify'])
    expect(onboarding.canContinue).toBe(true)
  })

  it('отключили единственный сервис — «Дальше» снова нет', () => {
    onboarding.update(info('yandex'), on)
    onboarding.update(info('yandex'), off)
    expect(onboarding.canContinue).toBe(false)
  })

  it('«Дальше» у старого аккаунта — предложение подсказок, поток закрывается', () => {
    onboarding.update(info('soundcloud'), on)
    onboarding.next()
    expect(onboarding.phase).toBe('tipsOffer')
    expect(onboarding.screen).toBeNull()
    expect(onboarding.done).toBe(false)
  })
})

describe('поток первого запуска: «Позже» на шаге 2', () => {
  beforeEach(async () => {
    fakeAccount.signedIn = true
    servicesStatus.mockResolvedValue(statusWith([]))
  })

  it('старый аккаунт: поток закрывается до следующего запуска, done не ставится', async () => {
    await onboarding.refresh()
    expect(onboarding.phase).toBe('service')
    onboarding.postpone()
    expect(onboarding.phase).toBe('none')
    expect(onboarding.screen).toBeNull()
    expect(store.has('onboarding.done')).toBe(false)
    await onboarding.refresh()
    expect(onboarding.phase).toBe('none')
    // следующий запуск — состояние с нуля
    onboarding.reset()
    await onboarding.refresh()
    expect(onboarding.phase).toBe('service')
  })

  it('новый аккаунт: «Позже» ничего не делает', async () => {
    await onboarding.register('anna', 'password1')
    await onboarding.refresh()
    onboarding.postpone()
    expect(onboarding.phase).toBe('service')
  })

  it('офлайн-режим закрывает шаг 2, выход из него возвращает', async () => {
    await onboarding.refresh()
    fakeOffline.on = true
    expect(onboarding.phase).toBe('none')
    fakeOffline.on = false
    expect(onboarding.phase).toBe('service')
  })
})

describe('поток первого запуска: ожидание первого синка', () => {
  const deferred = () => {
    let resolve!: () => void
    const promise = new Promise<void>((r) => (resolve = r))
    return { promise, resolve }
  }

  beforeEach(() => {
    fakeAccount.signedIn = true
  })

  it('входы с другого устройства приехали во время синка: шага 2 нет', async () => {
    const sync = deferred()
    fakeAccount.firstSync = sync.promise
    servicesStatus.mockResolvedValueOnce(statusWith([]))
    const pending = onboarding.refresh()
    await vi.waitFor(() => expect(servicesStatus).toHaveBeenCalledTimes(1))
    expect(onboarding.phase).toBe('loading')
    servicesStatus.mockResolvedValue(statusWith(['spotify']))
    sync.resolve()
    await pending
    expect(onboarding.phase).toBe('tipsOffer')
    expect(onboarding.connected.map((s) => s.key)).toEqual(['spotify'])
  })

  it('синк закончился, а входов нет — шаг 2', async () => {
    const sync = deferred()
    fakeAccount.firstSync = sync.promise
    servicesStatus.mockResolvedValue(statusWith([]))
    const pending = onboarding.refresh()
    await vi.waitFor(() => expect(servicesStatus).toHaveBeenCalledTimes(1))
    expect(onboarding.phase).toBe('loading')
    sync.resolve()
    await pending
    expect(onboarding.phase).toBe('service')
  })

  it('синк упал (промис аккаунта не падает, но завершается) — карточки', async () => {
    fakeAccount.firstSync = Promise.resolve()
    servicesStatus.mockResolvedValue(statusWith([]))
    await onboarding.refresh()
    expect(onboarding.phase).toBe('service')
  })

  it('синк завис дольше срока — карточки', async () => {
    vi.useFakeTimers()
    try {
      fakeAccount.firstSync = new Promise<void>(() => {})
      servicesStatus.mockResolvedValue(statusWith([]))
      const pending = onboarding.refresh()
      await vi.advanceTimersByTimeAsync(SYNC_WAIT_MS - 1)
      expect(onboarding.phase).toBe('loading')
      await vi.advanceTimersByTimeAsync(2)
      await pending
      expect(onboarding.phase).toBe('service')
    } finally {
      vi.useRealTimers()
    }
  })

  it('сервис уже есть локально — синк не ждём', async () => {
    fakeAccount.firstSync = new Promise<void>(() => {})
    servicesStatus.mockResolvedValue(statusWith(['soundcloud']))
    await onboarding.refresh()
    expect(onboarding.phase).toBe('tipsOffer')
  })

  it('новый аккаунт синк не ждёт: у него нечего приезжать', async () => {
    await onboarding.register('anna', 'password1')
    fakeAccount.firstSync = new Promise<void>(() => {})
    servicesStatus.mockResolvedValue(statusWith([]))
    await onboarding.refresh()
    expect(onboarding.phase).toBe('service')
  })

  it('вышли, пока ждали синк: старый ответ состояние не трогает', async () => {
    const sync = deferred()
    fakeAccount.firstSync = sync.promise
    servicesStatus.mockResolvedValue(statusWith([]))
    const pending = onboarding.refresh()
    await vi.waitFor(() => expect(servicesStatus).toHaveBeenCalledTimes(1))
    onboarding.reset()
    fakeAccount.signedIn = false
    sync.resolve()
    await pending
    fakeAccount.signedIn = true
    expect(onboarding.phase).toBe('loading')
  })
})

describe('поток первого запуска: новый аккаунт', () => {
  it('на устройстве, где поток уже пройден, новый аккаунт получает весь поток', async () => {
    store.set('onboarding.done', true)
    fakeAccount.signedIn = true
    servicesStatus.mockResolvedValue(statusWith([]))
    await onboarding.register('anna', 'password1')
    expect(onboarding.closed).toBe(false)
    await onboarding.refresh()
    expect(onboarding.phase).toBe('service')
    onboarding.update(info('spotify'), on)
    onboarding.next()
    expect(onboarding.phase).toBe('tips')
    onboarding.finish()
    expect(onboarding.phase).toBe('none')
  })

  it('регистрация помечает аккаунт новым до ответа сервера, ошибка снимает метку', async () => {
    let flagDuringCall = false
    fakeAccount.register.mockImplementation(async () => {
      flagDuringCall = onboarding.isNewAccount
    })
    await onboarding.register('anna', 'password1')
    expect(flagDuringCall).toBe(true)
    expect(fakeAccount.register).toHaveBeenCalledWith('anna', 'password1')

    onboarding.reset()
    fakeAccount.register.mockRejectedValue(new Error('занято'))
    await expect(onboarding.register('anna', 'password1')).rejects.toThrow('занято')
    expect(onboarding.isNewAccount).toBe(false)
  })

  it('после шага 2 новый аккаунт идёт в подсказки без предложения', async () => {
    await onboarding.register('anna', 'password1')
    fakeAccount.signedIn = true
    servicesStatus.mockResolvedValue(statusWith([]))
    await onboarding.refresh()
    expect(onboarding.phase).toBe('service')
    onboarding.update(info('spotify'), on)
    onboarding.next()
    expect(onboarding.phase).toBe('tips')
  })

  it('выход из аккаунта сбрасывает поток: следующий вход решает заново', async () => {
    await onboarding.register('anna', 'password1')
    fakeAccount.signedIn = true
    servicesStatus.mockResolvedValue(statusWith([]))
    await onboarding.refresh()
    onboarding.reset()
    fakeAccount.signedIn = false
    expect(onboarding.isNewAccount).toBe(false)
    expect(onboarding.status).toBeNull()
    expect(onboarding.phase).toBe('account')
  })
})

describe('поток первого запуска: настройки', () => {
  it('мусор в onboarding.tips — пустой список', () => {
    for (const junk of ['не json', '{"a":1}', '[1,2]', '["unknown"]', 42, null, undefined]) {
      store.set('onboarding.tips', junk)
      expect(onboarding.seenTips, String(junk)).toEqual([])
    }
  })

  it('список без мусора и дублей; сохранённый массив тоже читается', () => {
    store.set('onboarding.tips', '["search","search","bogus","mix"]')
    expect(onboarding.seenTips).toEqual(['search', 'mix'])
    store.set('onboarding.tips', ['player'])
    expect(onboarding.seenTips).toEqual(['player'])
  })

  it('markTipSeen дописывает id один раз, finish ставит done', () => {
    onboarding.markTipSeen('search')
    onboarding.markTipSeen('search')
    onboarding.markTipSeen('mix')
    expect(store.get('onboarding.tips')).toBe('["search","mix"]')
    onboarding.finish()
    expect(store.get('onboarding.done')).toBe(true)
  })
})

describe('подсказки (шаг 3)', () => {
  const everywhere = () => true
  const only = (...ids: string[]) => (id: string) => ids.includes(id)

  /** Старый аккаунт с сервисом: на экране предложение «Показать, что где?». */
  async function toOffer() {
    fakeAccount.signedIn = true
    servicesStatus.mockResolvedValue(statusWith(['soundcloud']))
    await onboarding.refresh()
  }

  /** Новый аккаунт после шага 2: подсказки идут сразу. */
  async function toTips() {
    await onboarding.register('anna', 'password1')
    fakeAccount.signedIn = true
    servicesStatus.mockResolvedValue(statusWith(['spotify']))
    await onboarding.refresh()
    onboarding.next()
  }

  it('предложение: «Показать» запускает подсказки, done не ставится', async () => {
    await toOffer()
    expect(onboarding.offerOn).toBe(true)
    expect(onboarding.tipsOn).toBe(false)
    onboarding.acceptOffer()
    expect(onboarding.tipsOn).toBe(true)
    expect(onboarding.offerOn).toBe(false)
    expect(store.get('onboarding.done')).toBeUndefined()
  })

  it('предложение: «Не надо» — done, больше не показываем', async () => {
    await toOffer()
    onboarding.declineOffer()
    expect(store.get('onboarding.done')).toBe(true)
    expect(onboarding.offerOn).toBe(false)
    expect(onboarding.tipsOn).toBe(false)
    expect(onboarding.phase).toBe('none')
  })

  it('«Показать» и «Не надо» без предложения ничего не делают', async () => {
    await toTips()
    onboarding.declineOffer()
    expect(onboarding.tipsOn).toBe(true)
    expect(store.get('onboarding.done')).toBeUndefined()
    onboarding.reset()
    onboarding.acceptOffer()
    expect(onboarding.tipsOn).toBe(false)
  })

  it('подсказки идут по порядку ядра и пропускают невидимые', async () => {
    await toTips()
    expect(onboarding.pickTip(everywhere)).toBe('search')
    onboarding.advanceTip('search', everywhere)
    expect(onboarding.pickTip(everywhere)).toBe('mix')
    // «Любимые» и «Плеер» сейчас не на экране — после «Sonar Mix» идут «Настройки»
    const visible = only('settings', 'sync')
    onboarding.advanceTip('mix', visible)
    expect(onboarding.pickTip(visible)).toBe('settings')
    expect(store.get('onboarding.tips')).toBe('["search","mix"]')
    expect(onboarding.tipsOn).toBe(true)
  })

  it('показанные подсказки не повторяются', async () => {
    await toTips()
    onboarding.advanceTip('search', everywhere)
    onboarding.advanceTip('mix', everywhere)
    expect(onboarding.pickTip(everywhere)).toBe('library')
  })

  it('последняя видимая: «Дальше» завершает поток — done и больше ничего', async () => {
    await toTips()
    const visible = only('search', 'sync')
    onboarding.advanceTip('search', visible)
    expect(onboarding.tipsOn).toBe(true)
    onboarding.advanceTip('sync', visible)
    expect(store.get('onboarding.done')).toBe(true)
    expect(onboarding.tipsOn).toBe(false)
    expect(onboarding.phase).toBe('none')
  })

  it('пройдены все шесть: done', async () => {
    await toTips()
    for (const id of ['search', 'mix', 'library', 'player', 'settings', 'sync'] as const) {
      expect(onboarding.pickTip(everywhere)).toBe(id)
      onboarding.advanceTip(id, everywhere)
    }
    expect(store.get('onboarding.done')).toBe(true)
    expect(onboarding.pickTip(everywhere)).toBeNull()
  })

  it('«Пропустить»: finish ставит done, показанные остаются как есть', async () => {
    await toTips()
    onboarding.advanceTip('search', everywhere)
    onboarding.finish()
    expect(store.get('onboarding.done')).toBe(true)
    expect(store.get('onboarding.tips')).toBe('["search"]')
    expect(onboarding.tipsOn).toBe(false)
  })

  it('«Дальше» вне подсказок (поток на шаге 2) ничего не отмечает', async () => {
    fakeAccount.signedIn = true
    servicesStatus.mockResolvedValue(statusWith([]))
    await onboarding.refresh()
    onboarding.advanceTip('search', everywhere)
    expect(store.has('onboarding.tips')).toBe(false)
    expect(onboarding.phase).toBe('service')
  })

  it('«Показать подсказки снова»: забывает показанные, снимает done, подсказки идут сразу', () => {
    fakeAccount.signedIn = true
    store.set('onboarding.done', true)
    store.set('onboarding.tips', '["search","mix","sync"]')
    expect(onboarding.phase).toBe('none')
    onboarding.showTipsAgain()
    expect(store.get('onboarding.tips')).toBe('[]')
    expect(onboarding.tipsOn).toBe(true)
    expect(onboarding.pickTip(everywhere)).toBe('search')
  })

  it('«Показать снова» не пишет done=false на диск: закрыли посреди повтора — следующий запуск ничего не покажет', () => {
    fakeAccount.signedIn = true
    store.set('onboarding.done', true)
    onboarding.showTipsAgain()
    expect(store.get('onboarding.done')).toBe(true)
    onboarding.advanceTip('search', everywhere)
    expect(onboarding.tipsOn).toBe(true)
    expect(store.get('onboarding.done')).toBe(true)
    // новый запуск приложения: память потока пуста, на диске done
    onboarding.reset()
    expect(onboarding.phase).toBe('none')
    expect(onboarding.tipsOn).toBe(false)
    expect(onboarding.offerOn).toBe(false)
    expect(store.get('onboarding.done')).toBe(true)
  })

  it('«Показать снова» не работает в офлайн-режиме и без входа', () => {
    store.set('onboarding.done', true)
    store.set('onboarding.tips', '["search"]')
    expect(onboarding.canShowTipsAgain).toBe(false)
    onboarding.showTipsAgain()
    expect(store.get('onboarding.done')).toBe(true)
    fakeAccount.signedIn = true
    fakeOffline.on = true
    expect(onboarding.canShowTipsAgain).toBe(false)
    onboarding.showTipsAgain()
    expect(store.get('onboarding.tips')).toBe('["search"]')
    expect(onboarding.tipsOn).toBe(false)
  })

  it('после повторного запуска подсказки заканчиваются так же: done', () => {
    fakeAccount.signedIn = true
    store.set('onboarding.done', true)
    onboarding.showTipsAgain()
    onboarding.advanceTip('search', only('search'))
    expect(store.get('onboarding.done')).toBe(true)
    expect(onboarding.tipsOn).toBe(false)
  })
})

describe('первый запуск при запоздалом обновлении статуса', () => {
  beforeEach(async () => {
    fakeAccount.signedIn = true
    servicesStatus.mockResolvedValue(statusWith([]))
    await onboarding.refresh()
  })

  function readLater(keys: string[]) {
    let resolve!: () => void
    const waiting = new Promise<void>((done) => { resolve = done })
    servicesStatus.mockReturnValueOnce(waiting.then(() => statusWith(keys)))
    const pending = onboarding.refresh()
    return async () => { resolve(); await pending }
  }

  it('запоздалый ответ не отменяет новый вход, другие сервисы сохраняются', async () => {
    const finish = readLater(['spotify'])
    onboarding.update(info('yandex'), on)
    await finish()
    expect(onboarding.connected.map((s) => s.key).sort()).toEqual(['spotify', 'yandex'])
    expect(onboarding.canContinue).toBe(true)
    onboarding.next()
    expect(onboarding.phase).toBe('tipsOffer')
  })

  it('ответ до отключения не открывает Дальше для отключённого сервиса', async () => {
    onboarding.update(info('yandex'), on)
    const finish = readLater(['yandex'])
    onboarding.update(info('yandex'), off)
    await finish()
    onboarding.next()
    expect(onboarding.canContinue).toBe(false)
    expect(onboarding.phase).toBe('service')
  })

  it('более свежий успешный снимок имеет приоритет при обратном порядке ответов', async () => {
    const finish = readLater(['spotify'])
    servicesStatus.mockResolvedValueOnce(statusWith(['youtube']))
    await onboarding.refresh()
    await finish()
    expect(onboarding.connected.map((s) => s.key)).toEqual(['youtube'])
  })

  it('сбой нового запроса не теряет последний доступный ответ', async () => {
    const finish = readLater(['spotify'])
    servicesStatus.mockRejectedValueOnce(new Error('нет сети'))
    await onboarding.refresh()
    await finish()
    expect(onboarding.connected.map((s) => s.key)).toEqual(['spotify'])
  })
})
