import { describe, expect, it, vi } from 'vitest'

let lang = 'ru'
vi.mock('./settings.svelte', () => ({ settings: { get: () => lang } }))

const { FALLBACK_TOAST_MS, canBackUp, canReturn, defaultFallbackOrder, fallbackNotice, fallbackOrder, fallbackToast, moveItem, playsFromLabel, playsFromService, qualityLabel } = await import('./fallback')
const { SERVICES, byId } = await import('./services')

describe('порядок резервных сервисов', () => {
  it('по умолчанию — реестр без Spotify и локальных файлов', () => {
    // Arrange / Act
    const order = defaultFallbackOrder()
    // Assert
    expect(order).toEqual(SERVICES.filter(canBackUp).map((s) => s.id))
    expect(order).not.toContain('sp')
    expect(order).not.toContain('local')
    expect(order.slice(0, 2)).toEqual(['sc', 'ym'])
  })

  it('Spotify и локальные файлы резервом быть не могут', () => {
    expect(canBackUp(byId('sp')!)).toBe(false)
    expect(canBackUp(byId('local')!)).toBe(false)
    expect(canBackUp(byId('yt')!)).toBe(true)
  })

  it('сохранённый порядок: свой — первым, мусор и повторы — прочь, забытые — в конец', () => {
    const order = fallbackOrder(['yt', 'yt', 'nope', 'sp', 42, 'sc'])
    expect(order[0]).toBe('yt')
    expect(order[1]).toBe('sc')
    expect(new Set(order).size).toBe(order.length)
    expect([...order].sort()).toEqual([...defaultFallbackOrder()].sort())
  })

  it('строка через запятую (телефон прежней версии) — тот же порядок', () => {
    expect(fallbackOrder('yt, sc,ym')).toEqual(['yt', 'sc', 'ym'])
  })

  it('не список (пусто, null, строка) — порядок по умолчанию', () => {
    for (const v of [undefined, null, '', 'sc', {}]) expect(fallbackOrder(v)).toEqual(defaultFallbackOrder())
  })
})

describe('перестановка', () => {
  it('переносит элемент и не трогает исходный список', () => {
    const list = ['sc', 'ym', 'yt', 'vk'] as const
    expect(moveItem(list, 0, 2)).toEqual(['ym', 'yt', 'sc', 'vk'])
    expect(moveItem(list, 3, 0)).toEqual(['vk', 'sc', 'ym', 'yt'])
    expect(list).toEqual(['sc', 'ym', 'yt', 'vk'])
  })

  it('за границами или на то же место — копия без изменений', () => {
    const list = ['a', 'b']
    const same = moveItem(list, 1, 1)
    expect(same).toEqual(list)
    expect(same).not.toBe(list)
    expect(moveItem(list, -1, 0)).toEqual(list)
    expect(moveItem(list, 0, 5)).toEqual(list)
  })
})

describe('всплывашка резервного сервиса', () => {
  it('по-русски — с предложным падежом сервиса', () => {
    lang = 'ru'
    expect(fallbackToast({ ref: 'yt:1', service: 'yt', from: 'sc', reason: 'unavailable' })).toBe(
      'Играет из YouTube Music — в SoundCloud недоступен',
    )
    expect(fallbackToast({ ref: 'sc:1', service: 'sc', from: 'ym', reason: 'preview' })).toBe(
      'Играет из SoundCloud — в Яндекс Музыке только отрывок',
    )
    expect(fallbackToast({ ref: 'ym:1', service: 'ym', from: 'sc', reason: 'failed' })).toBe(
      'Играет из Яндекс Музыка: SoundCloud не отдал поток',
    )
    expect(fallbackToast({ ref: 'ym:1', service: 'ym', from: 'sp', reason: 'premium' })).toBe(
      'Играет из Яндекс Музыка — в Spotify нужна подписка',
    )
  })

  it('по-английски — перевод из словаря', () => {
    lang = 'en'
    expect(fallbackToast({ ref: 'yt:1', service: 'yt', from: 'ym', reason: 'unavailable' })).toBe(
      'Playing from YouTube Music — unavailable on Yandex Music',
    )
    expect(fallbackToast({ ref: 'ym:1', service: 'ym', from: 'sc', reason: 'failed' })).toBe(
      "Playing from Yandex Music: SoundCloud didn't return the stream",
    )
    lang = 'ru'
  })

  it('«SoundCloud через Яндекс», пусто или чужой сервис — без всплывашки', () => {
    expect(fallbackToast({ ref: 'ym:1', service: 'ym', from: 'sc', reason: 'preferred' })).toBeNull()
    expect(fallbackToast(null)).toBeNull()
    expect(fallbackToast({ ref: 'x:1', service: 'xx' as 'sc', from: 'sc', reason: 'failed' })).toBeNull()
  })
})

describe('плашка качества', () => {
  it('свой сервис — только качество', () => {
    expect(qualityLabel('MP3 320', null)).toBe('MP3 320')
  })

  it('замена — качество и сервис, откуда играет', () => {
    expect(qualityLabel('MP3 320', { ref: 'ym:1', service: 'ym', from: 'sc', reason: 'preferred' })).toBe('MP3 320 · Яндекс Музыка')
  })

  it('неизвестный сервис замены — без названия', () => {
    expect(qualityLabel('AAC 160', { ref: 'x:1', service: 'xx' as 'sc', from: 'sc', reason: 'failed' })).toBe('AAC 160')
  })
})

describe('всплывашка резерва — одна на трек', () => {
  const via = { ref: 'ym:1', service: 'ym', from: 'sc', reason: 'preview' } as const

  it('новый трек — говорим, та же загрузка ещё раз — молчим, другой трек — снова', () => {
    lang = 'ru'
    const first = fallbackNotice(via, 'sc:1', null)
    expect(first).toEqual({ text: 'Играет из Яндекс Музыка — в SoundCloud только отрывок', shown: 'sc:1' })
    const again = fallbackNotice(via, 'sc:1', first.shown)
    expect(again).toEqual({ text: null, shown: 'sc:1' })
    expect(fallbackNotice(via, 'sc:2', again.shown).shown).toBe('sc:2')
  })

  it('трек без резерва сбрасывает память, «через Яндекс» — без всплывашки', () => {
    lang = 'ru'
    const plain = fallbackNotice(null, 'sc:2', 'sc:1')
    expect(plain).toEqual({ text: null, shown: null })
    expect(fallbackNotice(via, 'sc:1', plain.shown).text).not.toBeNull()
    expect(fallbackNotice({ ...via, reason: 'preferred' }, 'sc:3', null)).toEqual({ text: null, shown: null })
  })

  it('держится 4 секунды', () => {
    expect(FALLBACK_TOAST_MS).toBe(4000)
  })
})

describe('«Вернуть» в тосте резерва', () => {
  it('только после сбоя своего потока', () => {
    expect(canReturn({ ref: 'ym:1', service: 'ym', from: 'sc', reason: 'failed' })).toBe(true)
    expect(canReturn({ ref: 'ym:1', service: 'ym', from: 'sc', reason: 'unavailable' })).toBe(false)
    expect(canReturn({ ref: 'ym:1', service: 'ym', from: 'sc', reason: 'premium' })).toBe(false)
    expect(canReturn(null)).toBe(false)
  })
})

describe('подпись «играет с …» у трека Spotify', () => {
  const via = { ref: 'sc:9', service: 'sc', from: 'sp', reason: 'premium' } as const

  it('трек Spotify с заменой — сервис, откуда реально идёт звук', () => {
    expect(playsFromService('sp:abc', via)?.id).toBe('sc')
    expect(playsFromLabel('sp:abc', via)).toBe('играет с SoundCloud')
  })

  it('«Играть из» без замены — тоже источник', () => {
    expect(playsFromLabel('sp:abc', null, 'yt')).toBe('играет с YouTube Music')
  })

  it('замена важнее «Играть из»', () => {
    expect(playsFromService('sp:abc', { ...via, service: 'ym' }, 'yt')?.id).toBe('ym')
  })

  it('источник ещё не найден — молчим', () => {
    expect(playsFromLabel('sp:abc', null, null)).toBeNull()
  })

  it('резерв у любого сервиса — подпись; играет свой сервис — молчим', () => {
    expect(playsFromLabel('sc:1', { ref: 'ym:2', service: 'ym', from: 'sc', reason: 'unavailable' })).toBe('играет с Яндекс Музыка')
    expect(playsFromLabel('sc:1', null, 'sc')).toBeNull()
    expect(playsFromLabel('sp:abc', { ...via, service: 'sp' })).toBeNull()
    expect(playsFromLabel(null, via)).toBeNull()
  })
})
