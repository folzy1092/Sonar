import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Annotation } from './core/annotations'
import type { Lyrics, LyricsSnapshot } from './core/types'
import { LyricsLookup, sameTexts } from './core/lookup'

const fake = vi.hoisted(() => ({
  current: null as { ref: string } | null,
  lyrics: vi.fn(),
  offset: vi.fn(),
  setOffset: vi.fn(),
  annotations: vi.fn(),
  translate: vi.fn(),
  event: null as ((e: { payload: { ref: string; snapshot: LyricsSnapshot } }) => void) | null,
}))

// Подмена моста Tauri: тестируем настоящее действие меню без живой сети.
vi.mock('../player/player.svelte', () => ({ player: { get current() { return fake.current }, upNext: [] } }))
vi.mock('../lib/api', () => ({ api: {
  lyrics: fake.lyrics, lyricsOffset: fake.offset, setLyricsOffset: fake.setOffset, lyricsAnnotations: fake.annotations,
  lyricsTranslate: fake.translate, getSetting: vi.fn().mockResolvedValue(null),
} }))
vi.mock('../lib/i18n.svelte', () => ({ lang: () => 'ru', t: (s: string) => s }))
vi.mock('../lib/toast.svelte', () => ({ toast: { show: vi.fn() } }))
vi.mock('../lib/tauri', () => ({ isTauri: true }))
vi.mock('../lib/offline.svelte', () => ({ offline: { on: false } }))
vi.mock('../lib/account.svelte', () => ({ account: { signedIn: false, checked: true } }))
vi.mock('@tauri-apps/api/event', () => ({
  listen: async (_name: string, handler: typeof fake.event) => { fake.event = handler; return () => {} },
}))

const snapshot = (text: string, revision: number, synced = false): LyricsSnapshot => ({
  revision, lyrics: {
    source: synced ? 'lrclib' : 'genius',
    isSynced: synced,
    lines: [{ time: synced ? 3 : 0, duration: 1, text, isBackground: false }],
  },
})

function deferred<T>() {
  let resolve!: (result: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((a, b) => { resolve = a; reject = b })
  return { promise, resolve, reject }
}

const settle = async () => { for (let i = 0; i < 10; i++) await Promise.resolve() }
// В серверном режиме Vitest эффекты Svelte не запускаются автоматически.
const track = (store: unknown, ref: string) => {
  fake.current = { ref }
  void (store as { loadFor(track: { ref: string }): Promise<void> }).loadFor(fake.current)
}

describe('снимки текста', () => {
  it('не кладёт пустой результат в память и не подменяет текст пробелами', async () => {
    const cache = new LyricsLookup()
    const saved = snapshot('current', 3)
    const miss = { revision: 1, lyrics: null }
    expect(await cache.get('a', false, async () => miss)).toBeNull()
    expect(await cache.get('a', false, async () => saved)).toEqual(saved.lyrics)
    expect(await cache.get('a', true, async () => miss)).toEqual(saved.lyrics)
    expect(cache.accept('a', snapshot(' ', 4))).toEqual(saved.lyrics)
    expect(sameTexts(saved.lyrics, snapshot('current', 5, true).lyrics)).toBe(true)
  })

  it('ранний ответ не освобождает слот нового поиска и не заменяет фоновый снимок', async () => {
    const cache = new LyricsLookup()
    const old = deferred<LyricsSnapshot>()
    const fresh = deferred<LyricsSnapshot>()
    const older = cache.get('a', true, () => old.promise)
    const pending = cache.get('a', true, () => fresh.promise)
    old.resolve(snapshot('stale', 1))
    expect(await older).toBeNull()
    expect(cache.get('a', false, () => { throw new Error('лишний запрос') })).toBe(pending)
    cache.accept('a', snapshot('latest', 3, true))
    fresh.resolve(snapshot('new-ish', 2))
    expect((await pending)?.lines[0].text).toBe('latest')
    expect(cache.accept('a', snapshot('previous event', 1))?.lines[0].text).toBe('latest')
  })
})

describe('команда «Найти текст заново»', () => {
  afterEach(() => vi.useRealTimers())
  beforeEach(() => {
    vi.useFakeTimers()
    vi.resetModules()
    fake.current = null
    fake.event = null
    fake.lyrics.mockReset()
    fake.offset.mockReset().mockResolvedValue(0)
    fake.setOffset.mockReset().mockResolvedValue(undefined)
    fake.annotations.mockReset().mockResolvedValue([])
    fake.translate.mockReset().mockResolvedValue({ source: 'en', lines: ['перевод'] })
  })

  it('ручной выбор переживает возврат к треку, устаревший выбор отклоняется', async () => {
    const data = new Map<string, string>()
    vi.stubGlobal('localStorage', {
      getItem: (key: string) => data.get(key) ?? null,
      setItem: (key: string, value: string) => data.set(key, value),
      removeItem: (key: string) => data.delete(key),
    })
    try {
      fake.lyrics.mockResolvedValue(snapshot('auto', 1, true))
      const { lyrics } = await import('./lyrics.svelte')
      track(lyrics, 'sc:a')
      await settle()
      const owner = lyrics.editionOwner!
      const row = { title: 'A', duration: 100, warnings: [], lyrics: snapshot('picked', 2, true).lyrics! }
      expect(lyrics.chooseEdition(row, 'sc:a', owner)).toBe(true)
      track(lyrics, 'sc:b')
      expect(lyrics.chooseEdition(null, 'sc:a', owner)).toBe(false)
      track(lyrics, 'sc:a')
      await settle()
      expect(lyrics.data?.lines[0].text).toBe('picked')
      expect(lyrics.chooseEdition(null, 'sc:a', owner)).toBe(true)
      await settle()
      expect(lyrics.data?.lines[0].text).toBe('auto')
    } finally {
      vi.unstubAllGlobals()
      fake.lyrics.mockReset()
    }
  })

  it.each([0, -1.25])('позднее чтение сдвига не отменяет ручной выбор %s с', async sec => {
    const pending = deferred<number>()
    fake.offset.mockReturnValueOnce(pending.promise)
    fake.lyrics.mockResolvedValueOnce(snapshot('A', 1, true))
    const { lyrics } = await import('./lyrics.svelte')
    track(lyrics, 'sc:a')
    await settle()
    lyrics.setOffset(sec)
    expect(fake.setOffset).toHaveBeenCalledWith('sc:a', sec * 1000)
    pending.resolve(850)
    await settle()
    expect(lyrics.offset).toBe(sec)

    fake.offset.mockResolvedValueOnce(1400)
    fake.lyrics.mockResolvedValueOnce(snapshot('B', 1, true))
    track(lyrics, 'sc:b')
    await settle()
    expect(lyrics.offset).toBe(1.4)
  })

  it.each(['lyrics', 'both'] as const)('ошибка, пустой ответ и немедленный повтор сохраняют %s', async view => {
    const { lyrics } = await import('./lyrics.svelte')
    lyrics.view = view
    fake.lyrics.mockRejectedValueOnce(new Error('offline'))
    track(lyrics, 'sc:missing')
    await settle()
    expect(lyrics.lookupFailed).toBe(true)
    expect(lyrics.coverShown).toBe(true)
    fake.lyrics.mockResolvedValueOnce({ ...snapshot('  ', 2), refresh_outcome: 'missing' })
    void lyrics.reload()
    await vi.advanceTimersByTimeAsync(300)
    expect(lyrics.lookupFailed).toBe(false)
    expect(lyrics.status).toBe('none')
    expect(lyrics.shown).toBe(false)
    fake.lyrics.mockResolvedValueOnce({ ...snapshot('нашлось', 3), refresh_outcome: 'found' })
    void lyrics.reload()
    await vi.advanceTimersByTimeAsync(300)
    expect(lyrics.view).toBe(view)
    expect(lyrics.shown).toBe(true)
    expect(lyrics.coverShown).toBe(view === 'both')
    expect(fake.lyrics).toHaveBeenCalledTimes(3)
  })

  it('сохраняет экран и перевод при пустом ответе, ошибке и повторном неизменном результате', async () => {
    const original = snapshot('first lyrics', 1)
    fake.lyrics.mockResolvedValueOnce(original)
    const { lyrics } = await import('./lyrics.svelte')
    lyrics.init()
    track(lyrics, 'sc:a')
    await settle()
    expect(lyrics.status).toBe('ready')
    lyrics.toggleTranslate()
    await settle()
    expect(lyrics.translation).toEqual(['перевод'])

    const pending = deferred<LyricsSnapshot>()
    fake.lyrics.mockReturnValueOnce(pending.promise)
    lyrics.reload()
    expect(lyrics.data).toEqual(original.lyrics)
    expect(lyrics.status).toBe('ready')
    void lyrics.reload()
    expect(lyrics.checking).toBe(true)
    pending.resolve({ lyrics: null, revision: 2, refresh_outcome:'missing' })
    await settle()
    await vi.advanceTimersByTimeAsync(299)
    expect(lyrics.checking).toBe(true)
    await vi.advanceTimersByTimeAsync(1)
    expect(lyrics.checkResult).toBe('missing')
    await vi.advanceTimersByTimeAsync(3000)
    fake.lyrics.mockRejectedValueOnce(new Error('offline'))
    void lyrics.reload()
    await settle()
    await vi.advanceTimersByTimeAsync(300)
    expect(lyrics.checkResult).toBe('error')
    fake.lyrics.mockResolvedValueOnce({...original, refresh_outcome:'current'})
    void lyrics.reload()
    await settle()
    await vi.advanceTimersByTimeAsync(300)
    expect(lyrics.checkResult).toBe('current')

    expect(lyrics.data).toEqual(original.lyrics)
    expect(lyrics.translation).toEqual(['перевод'])
    expect(fake.annotations).toHaveBeenCalledTimes(1)
    expect(fake.translate).toHaveBeenCalledTimes(1)
    expect(fake.lyrics.mock.calls.map((args) => args[1])).toEqual([false, true, true, true])
  })

  it('поздние аннотации старого текста не затирают новые при повторном открытии', async () => {
    const old = deferred<Annotation[]>()
    const note = { lines: ['новая строка'], body: 'пояснение', reviewed: true }
    fake.annotations.mockReturnValueOnce(old.promise).mockResolvedValueOnce([note])
    fake.lyrics.mockResolvedValueOnce(snapshot('исходная строка', 1)).mockResolvedValueOnce(snapshot('B', 1))
    const { lyrics } = await import('./lyrics.svelte')
    lyrics.init()
    track(lyrics, 'sc:a')
    await settle()
    fake.event?.({ payload: { ref: 'sc:a', snapshot: snapshot('новая строка', 2) } })
    await settle()
    expect(lyrics.notes.get(0)).toEqual(note)
    old.resolve([])
    await settle()
    track(lyrics, 'sc:b')
    await settle()
    track(lyrics, 'sc:a')
    await settle()
    expect(lyrics.notes.get(0)).toEqual(note)
    expect(fake.annotations).toHaveBeenCalledTimes(3)
  })

  it('при A → B → A принимает последний поиск и сохраняет перевод при улучшении только тайминга', async () => {
    const previous = snapshot('A', 1)
    fake.lyrics.mockResolvedValueOnce(previous)
    const { lyrics } = await import('./lyrics.svelte')
    lyrics.init()
    track(lyrics, 'sc:a')
    await settle()
    lyrics.toggleTranslate()
    await settle()
    const old = deferred<LyricsSnapshot>()
    const latest = deferred<LyricsSnapshot>()
    fake.lyrics.mockReturnValueOnce(old.promise)
    void lyrics.reload()
    fake.lyrics.mockResolvedValueOnce(snapshot('B', 1))
    track(lyrics, 'sc:b')
    await settle()
    track(lyrics, 'sc:a')
    expect(lyrics.data?.lines[0].text).toBe('A')
    fake.lyrics.mockReturnValueOnce(latest.promise)
    void lyrics.reload()
    old.resolve({...snapshot('stale', 2), refresh_outcome:'text_updated'})
    await settle()
    await vi.advanceTimersByTimeAsync(300)
    expect(lyrics.data?.lines[0].text).toBe('A')
    expect(lyrics.checking).toBe(true)
    const synced = snapshot('A', 3, true)
    latest.resolve({...synced, refresh_outcome:'sync_updated'})
    await settle()
    await vi.advanceTimersByTimeAsync(300)
    expect(lyrics.checkResult).toBe('sync_updated')
    fake.event?.({ payload: { ref: 'sc:a', snapshot: snapshot('out-of-order event', 2) } })
    expect(lyrics.data?.isSynced).toBe(true)
    expect(lyrics.translation).toEqual(['перевод'])
  })
})
