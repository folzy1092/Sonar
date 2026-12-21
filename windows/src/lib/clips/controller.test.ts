import { describe, expect, it } from 'vitest'
import { ClipController, searchFailure, type ClipHost, type ClipTrack } from './controller'
import { clipChoices, readClipMemory, rememberClip, type ClipMemory } from './memory'
import type { ServerClip } from './candidates'
import { YT_ENDED, YT_PAUSED, YT_PLAYING } from './yt-embed'

const A: ClipTrack = { ref: 'sc:101', title: 'Signals', artist: 'Foo', artists: ['Foo'], durationMs: 200_000 }
const B: ClipTrack = { ref: 'sc:102', title: 'Harbor Lights', artist: 'Foo', artists: ['Foo'], durationMs: 210_000 }
const C: ClipTrack = { ref: 'sc:103', title: 'Paper Moon', artist: 'Foo', artists: ['Foo'], durationMs: 190_000 }
const clip = (id: string, title: string, extra: Partial<ServerClip> = {}): ServerClip =>
  ({ id, title, channel: 'Synthetic label', duration_s: 205, category: '10', embeddable: true, syndicated: true, ...extra })
const ok = (t: ClipTrack, id: string) => clip(id, `${t.artist} - ${t.title} (Official Video)`)

interface Call { q: { title: string; artists: string[]; durationMs?: number }; resolve: (v: unknown) => void; reject: (e: unknown) => void }

function setup(opts: { local?: string[]; blending?: boolean; transitioning?: boolean } = {}) {
  const calls: Call[] = []
  const timers: (() => void)[] = []
  let memory: ClipMemory = readClipMemory(null)
  const state = { offline: false, remotelyDisabled: false, playing: true, current: null as string | null, pauses: 0, resumes: 0, nexts: 0,
    commands: [] as string[], available: true, blending: !!opts.blending, transitioning: !!opts.transitioning, posMs: 0, seeks: [] as number[] }
  const host: ClipHost = {
    offline: () => state.offline,
    remotelyDisabled: () => state.remotelyDisabled,
    search: q => new Promise((resolve, reject) => { calls.push({ q, resolve, reject }) }),
    hasLocal: async ref => (opts.local ?? []).includes(ref),
    readMemory: () => memory,
    writeMemory: m => { memory = m },
    playing: () => state.playing,
    currentRef: () => state.current,
    frameAvailable: () => state.available,
    frameCommand: cmd => { state.commands.push(cmd) },
    pause: () => { state.pauses++; state.playing = false },
    resume: () => { state.resumes++; state.playing = true },
    next: () => { state.nexts++ },
    position: () => state.posMs,
    seek: ms => { state.seeks.push(ms); state.posMs = ms },
    transitioning: () => state.transitioning,
    blending: () => state.blending,
    later: fn => { timers.push(fn); return () => { const i = timers.indexOf(fn); if (i >= 0) timers.splice(i, 1) } },
  }
  const ctl = new ClipController(host)
  const play = async (t: ClipTrack) => { state.current = t.ref; ctl.setTrack(t); await flush() }
  return { ctl, calls, timers, state, play, memory: () => memory, setMemory: (m: ClipMemory) => { memory = m } }
}
const flush = () => new Promise(r => setTimeout(r, 0))
async function open(s: ReturnType<typeof setup>, t: ClipTrack) {
  s.ctl.setVisible(true)
  await s.play(t)
  s.ctl.enable()
  await flush()
}
const kind = (s: ReturnType<typeof setup>) => s.ctl.view.kind
const videoId = (s: ReturnType<typeof setup>) => s.ctl.view.kind === 'video' ? s.ctl.view.video.id : undefined

describe('дистанционное отключение клипов', () => {
  it('не запускает поиск и не сохраняет ручную ссылку, старый ответ отбрасывает и режим после снятия не включает', async () => {
    const s = setup()
    await open(s, A)
    expect(s.calls).toHaveLength(1)
    s.state.remotelyDisabled = true
    expect(s.ctl.playManual(A.ref, 'clipAAAAAA1')).toBe(false)
    s.ctl.enforceRemoteOff()
    s.calls[0].resolve({ items: [ok(A, 'clipAAAAAA1')] })
    await flush()
    expect(s.ctl.view.kind).toBe('off')
    expect(clipChoices(s.memory(), A.ref).selected).toBeUndefined()
    s.ctl.enable()
    await s.play(B)
    expect(s.calls).toHaveLength(1)
    s.state.remotelyDisabled = false
    s.ctl.enforceRemoteOff()
    expect(s.ctl.view.kind).toBe('off')
    s.ctl.enable()
    await flush()
    expect(s.calls).toHaveLength(2)
  })

  it.each([false, true])('останавливает активное видео, не нарушая ручную паузу (%s)', async (held) => {
    const s = setup()
    await open(s, A)
    const id = 'clipAAAAAA1'
    s.calls[0].resolve({ items: [ok(A, id)] })
    await flush()
    s.ctl.videoReady(A.ref, id)
    s.ctl.videoState(A.ref, id, YT_PLAYING)
    expect(s.ctl.driving).toBe(true)
    s.ctl.videoPaused(A.ref, id, held)
    s.state.remotelyDisabled = true
    s.ctl.videoState(A.ref, id, YT_ENDED)
    s.ctl.enforceRemoteOff()
    s.ctl.enforceRemoteOff()
    expect(s.state.commands).toEqual(['pauseVideo'])
    expect(s.state.resumes).toBe(held ? 0 : 1)
    expect(s.state.nexts).toBe(0)
    expect(s.ctl.driving).toBe(false)
  })
})

describe('режим «Клипы»: поиск по смене записи', () => {
  it('гостевой каталог открывает совпавший клип и предлагает вариант со вступлением вручную', async () => {
    const s = setup()
    const guest = { title: A.title, channel: A.artist, source: 'youtube-music', artists: [A.artist] }
    await open(s, A)
    s.calls[0].resolve({ items: [
      { ...guest, id: 'guestWrong1', title: 'Other song', duration_s: 200 },
      { ...guest, id: 'guestClip01', duration_s: 205 },
    ] })
    await flush()
    expect(s.ctl.view).toMatchObject({ kind: 'video', video: { id: 'guestClip01', source: 'auto', official: true }, phase: 'loading' })
    expect(s.state.pauses).toBe(0)

    await s.play(B)
    s.calls[1].resolve({ items: [
      { ...guest, id: 'guestWrong1', duration_s: 210 },
      { ...guest, id: 'guestIntro1', title: B.title, duration_s: 290 },
    ] })
    await flush()
    expect(s.ctl.view).toMatchObject({ kind: 'none', reason: 'weak', options: [{ id: 'guestIntro1', official: true }] })
  })

  it('два похожих OMV требуют выбора, ручной поиск отличает метку каталога от названия', async () => {
    const s = setup()
    const guest = { title: A.title, channel: A.artist, source: 'youtube-music', artists: [A.artist], duration_s: 200 }
    await open(s, A)
    s.calls[0].resolve({ items: [{ ...guest, id: 'guestClip01' }, { ...guest, id: 'guestClip02' }] })
    await flush()
    expect(s.ctl.view).toMatchObject({ kind: 'choose', close: true, options: [
      { id: 'guestClip01', official: true }, { id: 'guestClip02', official: true },
    ] })
    expect(s.ctl.searchFor(A.ref, 'Foo Signals')).toBe(true)
    s.calls[1].resolve({ items: [ok(A, 'clipAAAAAA1'), { ...guest, id: 'guestClip03' }] })
    await flush()
    expect(s.ctl.view).toMatchObject({ kind: 'choose', close: false, options: [
      { id: 'clipAAAAAA1', official: false }, { id: 'guestClip03', official: true },
    ] })
    s.ctl.pick('guestClip03')
    expect(s.ctl.view).toMatchObject({ kind: 'video', video: { source: 'chosen', official: true } })
    expect(s.state.pauses).toBe(0)
  })

  it('A → B → C: поздний ответ B не включает чужой клип, сбой C не трогает музыку и режим', async () => {
    const s = setup()
    await open(s, A)
    expect(s.calls).toHaveLength(1)
    expect(s.calls[0].q).toEqual({ title: 'Signals', artists: ['Foo'], durationMs: 200_000 })
    s.calls[0].resolve({ items: [ok(A, 'clipAAAAAA1')] })
    await flush()
    expect(s.ctl.view).toMatchObject({ kind: 'video', video: { id: 'clipAAAAAA1', official: false } })

    await s.play(B)
    expect(kind(s)).toBe('searching')
    await s.play(C)
    expect(s.calls.map(c => c.q.title)).toEqual(['Signals', 'Harbor Lights', 'Paper Moon'])
    s.calls[1].resolve({ items: [ok(B, 'clipBBBBBB1')] })
    await flush()
    expect(s.ctl.view).toEqual({ kind: 'searching', ref: C.ref })
    s.calls[2].reject(new Error('clip_search_unavailable'))
    await flush()
    expect(s.ctl.view).toMatchObject({ kind: 'none', ref: C.ref, reason: 'unavailable' })
    expect(s.ctl.enabled).toBe(true)
    expect(s.state.pauses).toBe(0)
    expect(s.state.playing).toBe(true)
  })

  it('тот же ref (перерисовка, повтор трека, возврат из меню) не ищет заново', async () => {
    const s = setup()
    await open(s, A)
    s.calls[0].resolve({ items: [ok(A, 'clipAAAAAA1')] })
    await flush()
    await s.play({ ...A, title: 'Signals ' })
    s.ctl.setTrack({ ...A })
    await flush()
    expect(s.calls).toHaveLength(1)
    expect(videoId(s)).toBe('clipAAAAAA1')
  })

  it('офлайн — ни одного запроса, честная причина; сеть вернулась — поиск', async () => {
    const s = setup()
    s.state.offline = true
    await open(s, A)
    expect(s.calls).toHaveLength(0)
    expect(s.ctl.view).toMatchObject({ kind: 'none', reason: 'offline' })
    s.state.offline = false
    s.ctl.networkChanged()
    await flush()
    expect(s.calls).toHaveLength(1)
  })

  it('выключение во время поиска отменяет его: поздний ответ ничего не включает', async () => {
    const s = setup()
    await open(s, A)
    s.ctl.toggle()
    expect(kind(s)).toBe('off')
    s.calls[0].resolve({ items: [ok(A, 'clipAAAAAA1')] })
    await flush()
    expect(kind(s)).toBe('off')
    expect(s.state.pauses).toBe(0)
  })

  it('скрытый экран не ищет и не держит YouTube; возврат проверяет текущий ref', async () => {
    const s = setup()
    await s.play(A)
    s.ctl.enable()
    await flush()
    expect(s.calls).toHaveLength(0)
    expect(kind(s)).toBe('idle')
    s.ctl.setVisible(true)
    await flush()
    expect(s.calls).toHaveLength(1)
    s.ctl.setVisible(false)
    s.calls[0].resolve({ items: [ok(A, 'clipAAAAAA1')] })
    await flush()
    expect(kind(s)).toBe('idle')
  })

  it('локальный видеофон важнее YouTube: поиска нет', async () => {
    const s = setup({ local: [A.ref] })
    await open(s, A)
    expect(s.calls).toHaveLength(0)
    expect(s.ctl.view).toEqual({ kind: 'local', ref: A.ref })
  })

  it('сохранённый выбор показывается без поиска', async () => {
    const s = setup()
    s.setMemory(rememberClip(null, A.ref, 'savedAAAAA1', 'choose'))
    await open(s, A)
    expect(s.calls).toHaveLength(0)
    expect(s.ctl.view).toMatchObject({ kind: 'video', video: { id: 'savedAAAAA1', source: 'saved' } })
    expect(s.ctl.view).not.toHaveProperty('video.official')
  })

  it('коды сервера → причины', () => {
    expect(searchFailure(new Error('clip_search_unconfigured'))).toBe('unconfigured')
    expect(searchFailure('clip_search_quota')).toBe('quota')
    expect(searchFailure('clip_search_limit')).toBe('limit')
    expect(searchFailure('signed_out')).toBe('signed_out')
    expect(searchFailure('boom')).toBe('error')
  })
})

describe('ранжирование в контроллере', () => {
  it('два почти равных кандидата — выбор с каналом и длительностью, без автозапуска', async () => {
    const s = setup()
    await open(s, A)
    s.calls[0].resolve({ items: [ok(A, 'clipAAAAAA1'), clip('clipAAAAAA2', 'Foo — Signals [Official Music Video]', { channel: 'Other label', duration_s: 230 })] })
    await flush()
    expect(s.ctl.view).toMatchObject({ kind: 'choose', close: true })
    if (s.ctl.view.kind !== 'choose') return
    expect(s.ctl.view.options.map(o => [o.id, o.channel, o.durationSec]).sort()).toEqual([
      ['clipAAAAAA1', 'Synthetic label', 205], ['clipAAAAAA2', 'Other label', 230]])
    s.ctl.pick('clipAAAAAA2')
    expect(s.ctl.view).toMatchObject({ kind: 'video', video: { id: 'clipAAAAAA2', source: 'chosen' } })
    expect(clipChoices(s.memory(), A.ref).selected).toBe('clipAAAAAA2')
  })

  it('слабое совпадение — видео не включается, причина и варианты для ручного выбора', async () => {
    const s = setup()
    await open(s, A)
    s.calls[0].resolve({ items: [clip('clipWEAKAA1', 'Bar - Another Song (Official Video)')] })
    await flush()
    expect(s.ctl.view).toMatchObject({ kind: 'none', reason: 'weak' })
    s.calls.length = 0
    await s.play(B)
    s.calls[0].resolve({ items: [] })
    await flush()
    expect(s.ctl.view).toMatchObject({ kind: 'none', reason: 'not_found', options: [] })
  })

  it('«Это не тот клип» запоминает отказ и берёт следующий без нового поиска', async () => {
    const s = setup()
    await open(s, A)
    s.calls[0].resolve({ items: [ok(A, 'clipAAAAAA1'), clip('clipAAAAAA2', 'Foo - Signals (Live at Studio)')] })
    await flush()
    expect(videoId(s)).toBe('clipAAAAAA1')
    s.ctl.reject()
    expect(clipChoices(s.memory(), A.ref).excluded.has('clipAAAAAA1')).toBe(true)
    expect(s.calls).toHaveLength(1)
    // оставшийся — живая версия, не клип оригинала: автозапуска нет
    expect(s.ctl.view).toMatchObject({ kind: 'none', reason: 'weak' })
    // при возврате к записи отвергнутый не возвращается
    await s.play(B)
    await s.play(A)
    expect(s.calls).toHaveLength(2)
    expect(kind(s)).not.toBe('video')
  })

  it('«Выбрать другой» показывает список без нового поиска', async () => {
    const s = setup()
    await open(s, A)
    s.calls[0].resolve({ items: [ok(A, 'clipAAAAAA1'), clip('clipOTHER01', 'Foo - Signals (Lyric Video)')] })
    await flush()
    s.ctl.chooseOther()
    expect(s.ctl.view).toMatchObject({ kind: 'choose', close: false })
    if (s.ctl.view.kind === 'choose') expect(s.ctl.view.options.map(o => o.id)).toEqual(['clipAAAAAA1', 'clipOTHER01'])
    expect(s.calls).toHaveLength(1)
  })
})

describe('звук: одна дорожка за раз', () => {
  async function playing(s: ReturnType<typeof setup>) {
    await open(s, A)
    s.calls[0].resolve({ items: [ok(A, 'clipAAAAAA1')] })
    await flush()
  }

  it('автопоиск и готовность не забирают звук; клик в плеере передаёт управление; возврат снимает паузу', async () => {
    const s = setup()
    await playing(s)
    expect(s.state.pauses).toBe(0)
    s.ctl.videoReady(A.ref, 'clipAAAAAA1')
    expect(s.ctl.view).toMatchObject({ phase: 'cued' })
    s.ctl.videoState(A.ref, 'clipAAAAAA1', 3) // buffering
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_ENDED)
    expect(s.state.pauses).toBe(0)
    expect(s.state.nexts).toBe(0)
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PLAYING)
    expect(s.state.pauses).toBe(1)
    expect(s.ctl.view).toMatchObject({ kind: 'video', phase: 'playing' })
    s.ctl.skip()
    expect(s.state.resumes).toBe(1)
    expect(s.ctl.view).toEqual({ kind: 'skipped', ref: A.ref })
    // пропуск — только для этой записи
    await s.play(B)
    expect(s.calls).toHaveLength(2)
  })

  it('Sonar не возобновляется, если паузу поставил не клип или пользователь уже сам включил музыку', async () => {
    const s = setup()
    s.state.playing = false
    await playing(s)
    s.ctl.videoReady(A.ref, 'clipAAAAAA1')
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PLAYING)
    s.ctl.skip()
    expect(s.state.resumes).toBe(0)

    const t = setup()
    await playing(t)
    t.ctl.videoReady(A.ref, 'clipAAAAAA1')
    t.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PLAYING)
    t.state.playing = true
    t.ctl.sonarStarted()
    expect(t.ctl.view).toMatchObject({ kind: 'video', phase: 'yielded' })
    t.ctl.disable()
    expect(t.state.resumes).toBe(0)
  })

  it('видео уступило Sonar и снова «играет» в YouTube — звук Sonar снова на паузе', async () => {
    const s = setup()
    await playing(s)
    s.ctl.videoReady(A.ref, 'clipAAAAAA1')
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PLAYING)
    s.state.playing = true
    s.ctl.sonarStarted()
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PAUSED)
    expect(s.state.pauses).toBe(1)
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PLAYING)
    expect(s.state.pauses).toBe(2)
    expect(s.ctl.view).toMatchObject({ phase: 'playing' })
  })

  it('конец видео продвигает очередь один раз', async () => {
    const s = setup()
    await playing(s)
    s.ctl.videoReady(A.ref, 'clipAAAAAA1')
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PLAYING)
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_ENDED)
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_ENDED)
    expect(s.state.nexts).toBe(1)
    expect(s.ctl.view).toEqual({ kind: 'skipped', ref: A.ref })
  })

  it('ошибка встройки: честная причина, Sonar как был, недоступный ролик запомнен', async () => {
    const s = setup()
    await playing(s)
    s.ctl.videoReady(A.ref, 'clipAAAAAA1')
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PLAYING)
    s.ctl.videoError(A.ref, 'clipAAAAAA1', 150)
    expect(s.ctl.view).toMatchObject({ kind: 'failed', failure: 'not_embeddable' })
    expect(s.state.resumes).toBe(1)
    expect(clipChoices(s.memory(), A.ref).excluded.has('clipAAAAAA1')).toBe(true)
    // сообщение от уже закрытого плеера не меняет экран
    s.ctl.videoError(A.ref, 'clipAAAAAA1', 'timeout')
    expect(s.ctl.view).toMatchObject({ failure: 'not_embeddable' })
  })

  it('поздний PLAYING старого кадра между сменой очереди и setTrack не делает клип источником', async () => {
    const s = setup()
    await playing(s)
    s.ctl.videoReady(A.ref, 'clipAAAAAA1')
    s.state.current = B.ref
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PLAYING)
    expect(s.ctl.driving).toBe(false)
    expect(s.state.playing).toBe(true)
    expect(s.state.pauses).toBe(0)
    await s.play(B)
    s.ctl.videoPaused(A.ref, 'clipAAAAAA1', true)
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_ENDED)
    expect(s.state.resumes).toBe(0)
    expect(s.state.nexts).toBe(0)
  })

  it('событие старого видео после смены трека игнорируется', async () => {
    const s = setup()
    await playing(s)
    await s.play(B)
    s.ctl.videoReady(A.ref, 'clipAAAAAA1')
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PLAYING)
    expect(s.state.pauses).toBe(0)
  })

  it('не входит в клип посреди перехода; после него снова ждёт нажатия в кадре', async () => {
    const s = setup({ transitioning: true })
    await playing(s)
    s.ctl.videoReady(A.ref, 'clipAAAAAA1')
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PLAYING)
    expect(s.ctl.view).toMatchObject({ phase: 'held' })
    expect(s.state.pauses).toBe(0)
    s.state.transitioning = false
    s.timers.shift()!()
    expect(s.ctl.view).toMatchObject({ phase: 'cued' })
    expect(s.state.pauses).toBe(0)
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PLAYING)
    expect(s.ctl.view).toMatchObject({ phase: 'playing' })
    expect(s.state.pauses).toBe(1)
  })

  it('при сведении/фиксированном темпе клип только по явному согласию', async () => {
    const s = setup({ blending: true })
    await playing(s)
    expect(s.ctl.view).toMatchObject({ kind: 'confirm' })
    s.ctl.confirm()
    expect(s.ctl.view).toMatchObject({ kind: 'video', phase: 'loading' })
    // согласие — на включённый режим, следующий трек не спрашивает снова
    await s.play(B)
    s.calls[1].resolve({ items: [ok(B, 'clipBBBBBB1')] })
    await flush()
    expect(kind(s)).toBe('video')
  })

  it('повтор той же ссылки сохраняет кадр, позицию, фазу и паузу музыки; после ошибки создаётся новый кадр', async () => {
    const s = setup()
    await playing(s)
    const id = 'clipAAAAAA1'
    s.ctl.videoReady(A.ref, id)
    expect(s.ctl.playManual(A.ref, id)).toBe(true)
    expect(s.ctl.view).toMatchObject({ phase: 'starting' })
    expect(s.state.commands).toEqual(['playVideo'])
    s.ctl.videoState(A.ref, id, YT_PLAYING)
    s.ctl.videoTime(A.ref, id, 23)
    const active = s.ctl.view
    s.ctl.playManual(A.ref, id)
    expect(s.ctl.view).toBe(active)
    expect(s.state.pauses).toBe(1)
    expect(s.state.resumes).toBe(0)
    s.ctl.videoError(A.ref, id, 'timeout')
    expect(s.ctl.view.kind).toBe('failed')
    expect(s.state.resumes).toBe(1)
    expect(s.ctl.playManual(A.ref, id)).toBe(true)
    const retry = s.ctl.view
    expect(retry).toMatchObject({ kind: 'video', phase: 'loading' })
    if (active.kind === 'video' && retry.kind === 'video') expect(retry.instance).not.toBe(active.instance)
    s.ctl.videoReady(A.ref, id)
    expect(s.ctl.view).toMatchObject({ phase: 'starting' })
    expect(s.state.pauses).toBe(1) // пока второй iframe не подтвердил PLAYING
  })

  it('ручная ссылка — тот же плеер, выбор запоминается; чужой трек — отказ', async () => {
    const s = setup()
    s.ctl.setVisible(true)
    await s.play(A)
    expect(s.ctl.playManual(B.ref, 'manualAAAA1')).toBe(false)
    expect(s.ctl.playManual(A.ref, 'bad id')).toBe(false)
    expect(s.ctl.playManual(A.ref, 'manualAAAA1')).toBe(true)
    expect(s.ctl.enabled).toBe(true)
    expect(s.ctl.view).toMatchObject({ kind: 'video', video: { id: 'manualAAAA1', source: 'manual' } })
    expect(s.ctl.view).not.toHaveProperty('video.official')
    expect(clipChoices(s.memory(), A.ref).selected).toBe('manualAAAA1')
    expect(s.calls).toHaveLength(0)
  })
})

describe('клип — единственный источник: пауза, возврат, запрет автозапуска', () => {
  async function driving(s: ReturnType<typeof setup>) {
    await open(s, A)
    s.calls[0].resolve({ items: [ok(A, 'clipAAAAAA1')] })
    await flush()
    s.ctl.videoReady(A.ref, 'clipAAAAAA1')
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PLAYING)
  }

  it('пока клип играет — driving; пауза клипа не переключает источник и не включает музыку', async () => {
    const s = setup()
    s.state.posMs = 42_000
    await driving(s)
    expect(s.ctl.driving).toBe(true)
    s.ctl.videoPaused(A.ref, 'clipAAAAAA1', true)
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PAUSED)
    expect(s.ctl.driving).toBe(true)
    expect(s.state.resumes).toBe(0)
    expect(s.state.playing).toBe(false)
  })

  it('возврат к треку после ручной паузы клипа: место музыки на месте, сама не стартует', async () => {
    const s = setup()
    s.state.posMs = 42_000
    await driving(s)
    s.ctl.videoPaused(A.ref, 'clipAAAAAA1', true)
    s.ctl.skip()
    expect(s.state.resumes).toBe(0)
    expect(s.state.playing).toBe(false)
    expect(s.state.posMs).toBe(42_000)
  })

  it('возврат к треку: позиция музыки, сдвинутая за время клипа, восстанавливается', async () => {
    const s = setup()
    s.state.posMs = 42_000
    await driving(s)
    s.state.posMs = 90_000 // кто-то перемотал Sonar, пока звучал клип
    s.ctl.skip()
    expect(s.state.seeks).toEqual([42_000])
    expect(s.state.resumes).toBe(1)
    // мелкий дрейф не дёргает перемотку
    const t = setup()
    t.state.posMs = 42_000
    await driving(t)
    t.state.posMs = 42_400
    t.ctl.skip()
    expect(t.state.seeks).toEqual([])
  })

  it('пауза снята — музыка при выходе снова продолжается', async () => {
    const s = setup()
    await driving(s)
    s.ctl.videoPaused(A.ref, 'clipAAAAAA1', true)
    s.ctl.videoPaused(A.ref, 'clipAAAAAA1', false)
    s.ctl.skip()
    expect(s.state.resumes).toBe(1)
  })

  it('браузер не дал запустить видео: музыка как была, фаза blocked; потом клик в кадре — снова клип', async () => {
    const s = setup()
    await driving(s)
    s.ctl.videoBlocked(A.ref, 'clipAAAAAA1')
    expect(s.ctl.view).toMatchObject({ kind: 'video', phase: 'blocked' })
    expect(s.ctl.driving).toBe(false)
    expect(s.state.resumes).toBe(1)
    expect(s.state.playing).toBe(true)
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_PLAYING)
    expect(s.ctl.view).toMatchObject({ phase: 'playing' })
    expect(s.state.pauses).toBe(2)
  })

  it('блок после ручной паузы — не блок: музыку не запускаем', async () => {
    const s = setup()
    await driving(s)
    s.ctl.videoPaused(A.ref, 'clipAAAAAA1', true)
    s.ctl.videoBlocked(A.ref, 'clipAAAAAA1')
    expect(s.state.resumes).toBe(0)
    expect(s.ctl.view).toMatchObject({ phase: 'playing' })
  })

  it('события старого клипа (пауза, блок, конец) после смены трека ничего не делают', async () => {
    const s = setup()
    await driving(s)
    await s.play(B)
    const before = { ...s.state }
    s.ctl.videoPaused(A.ref, 'clipAAAAAA1', true)
    s.ctl.videoBlocked(A.ref, 'clipAAAAAA1')
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_ENDED)
    expect(s.state.nexts).toBe(before.nexts)
    expect(s.state.resumes).toBe(before.resumes)
    expect(s.ctl.view).toEqual({ kind: 'searching', ref: B.ref })
  })

  it('конец клипа после паузы и снятия паузы — всё равно ровно один переход', async () => {
    const s = setup()
    await driving(s)
    s.ctl.videoPaused(A.ref, 'clipAAAAAA1', true)
    s.ctl.videoPaused(A.ref, 'clipAAAAAA1', false)
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_ENDED)
    s.ctl.videoState(A.ref, 'clipAAAAAA1', YT_ENDED)
    expect(s.state.nexts).toBe(1)
    expect(s.state.resumes).toBe(0)
  })
})

describe('один явный запуск клипа и поиск в меню', () => {
  it('подтверждение вместо сведения отправляет play один раз; отказ возвращает звук Sonar', async () => {
    const s = setup({blending:true}); await open(s,A)
    s.calls[0].resolve({items:[ok(A,'clipAAAAAA1')]}); await flush()
    s.ctl.confirm(); s.ctl.videoReady(A.ref,'clipAAAAAA1'); s.ctl.videoReady(A.ref,'clipAAAAAA1')
    expect(s.state.commands).toEqual(['playVideo'])
    expect(s.ctl.driving).toBe(false); expect(s.state.pauses).toBe(0)
    s.ctl.videoBlocked(A.ref,'clipAAAAAA1')
    expect(s.state.playing).toBe(true); expect(s.state.resumes).toBe(0)
    expect(s.ctl.view).toMatchObject({phase:'blocked'})
    s.ctl.videoState(A.ref,'clipAAAAAA1',YT_PLAYING)
    expect(s.ctl.driving).toBe(true); expect(s.state.playing).toBe(false)
  })
  it('пауза пока ожидаем YouTube: отменяет попытку, запоздалый PLAYING не забирает звук', async () => {
    const s = setup(); await open(s,A)
    s.calls[0].resolve({items:[]}); await flush()
    s.ctl.playManual(A.ref,'clipAAAAAA1'); s.ctl.videoReady(A.ref,'clipAAAAAA1')
    expect(s.state.playing).toBe(true)
    const old = s.ctl.view
    expect(s.ctl.cancelStarting(true)).toBe(true)
    expect(s.state.playing).toBe(false)
    expect(s.ctl.view).toMatchObject({phase:'loading'})
    if (old.kind === 'video' && s.ctl.view.kind === 'video') expect(s.ctl.view.instance).not.toBe(old.instance)
    s.ctl.videoState(A.ref,'clipAAAAAA1',YT_PLAYING)
    expect(s.ctl.driving).toBe(false)
    s.ctl.videoReady(A.ref,'clipAAAAAA1')
    expect(s.ctl.view).toMatchObject({phase:'cued'})
  })
  it('«Смотреть» из меню для уже готового кадра: одна попытка после закрытия, не при каждом наведении', async () => {
    const s = setup(); await open(s,A)
    s.calls[0].resolve({items:[ok(A,'clipAAAAAA1')]}); await flush()
    s.ctl.videoReady(A.ref,'clipAAAAAA1'); s.state.available=false
    s.ctl.playManual(A.ref,'clipAAAAAA1')
    expect(s.state.commands).toEqual([]); expect(s.state.playing).toBe(true)
    s.state.available=true; s.ctl.frameUncovered(); s.ctl.frameUncovered()
    expect(s.state.commands).toEqual(['playVideo'])
    expect(s.ctl.view).toMatchObject({phase:'starting'})
  })
  it('выбор из старой выдачи до следующего рендера или перехода в офлайн ничего не сохраняет', async () => {
    const s = setup(); await open(s,A)
    s.calls[0].resolve({items:[]}); await flush()
    s.ctl.searchFor(A.ref,'live'); s.calls[1].resolve({items:[ok(A,'clipAAAAAA1')]}); await flush()
    s.state.current = B.ref
    s.ctl.pick('clipAAAAAA1')
    expect(kind(s)).toBe('choose')
    s.state.current = A.ref; s.state.offline = true
    s.ctl.pick('clipAAAAAA1')
    expect(s.ctl.playManual(A.ref,'clipAAAAAA1')).toBe(false)
    expect(clipChoices(s.memory(), A.ref).selected).toBeUndefined()
  })
  it('ручной запрос: только по нажатию, выдача без автозапуска, прошлый трек не побеждает', async () => {
    const s = setup(); await open(s,A); s.calls[0].resolve({items:[]}); await flush()
    expect(s.ctl.searchFor(A.ref,'  ')).toBe(false)
    expect(s.ctl.searchFor(A.ref,' my clip ')).toBe(true)
    expect(s.calls[1].q).toEqual({title:'my clip',artists:[]})
    s.calls[1].resolve({items:[ok(A,'clipAAAAAA1'),clip('clipBBBBBB1','private',{embeddable:false})]}); await flush()
    expect(s.ctl.view).toMatchObject({kind:'choose',options:[{id:'clipAAAAAA1'}]})
    expect(s.state.commands).toEqual([])
    s.ctl.searchFor(A.ref,'next result'); await s.play(B)
    s.calls[2].resolve({items:[ok(A,'clipAAAAAA1')]}); await flush()
    expect(s.ctl.view).toEqual({kind:'searching',ref:B.ref})
  })
})
