// Живая часть /t/#…: разбор хэша, шапка, кнопки сервисов, текст (lrclib → сервер Sonar), плеер по «Слушать».
// Встройки YouTube и SoundCloud ведём их собственным протоколом postMessage — без их JS API на странице.
import { browserPlatform } from '../lib/account-download'
import { SHARE_VERSION, decodeShare, normalize, type ShareData, type SharePlayer } from '../lib/share-link'
import {
  appLink,
  bestHit,
  coverUrl,
  embedUrl,
  formatTime,
  lineAt,
  fromServer,
  lyricsInOrder,
  lyricsPairs,
  parseLrc,
  serverPair,
  serviceLinks,
  type LrcLine,
  type LrclibHit,
  type Lyrics,
  type LyricsSource,
} from '../lib/track-page'

interface Strings {
  lang: string
  play: string
  pause: string
  loading: string
  via: Record<SharePlayer, string>
  noPlayer: string
  embedError: string
  embedTimeout: string
  lyricsLoading: string
  lyricsNone: string
  lyricsPlain: string
  lyricsError: string
  credit: Record<LyricsSource, string>
  direct: string
  search: string
  by: string
  names: Record<string, string>
}

const LRCLIB = 'https://lrclib.net/api'
const LYRICS_TIMEOUT_MS = 8000
const SERVER_LYRICS_TIMEOUT_MS = 20000
const YT_ORIGIN = 'https://www.youtube-nocookie.com'
const SC_ORIGIN = 'https://w.soundcloud.com'
const EMBED_READY_TIMEOUT_MS = 12_000
// Interpolate between widget samples, not all the way to the end of a silent connection.
const CLOCK_LOOKAHEAD_S = 3
const MAX_DEBUG_EVENTS = 64

const $ = <T extends Element = HTMLElement>(root: ParentNode, sel: string) => root.querySelector<T>(sel)

// ——— плеер ———

interface Player {
  play(): void
  pause(): void
  seek(sec: number): void
  reconnect(): void
}

interface Clock {
  /** Позиция из плеера и когда она пришла — между сообщениями дотягиваем сами, чтобы караоке шло плавно. */
  pos: number
  at: number
  playing: boolean
  buffering: boolean
  duration: number
}

const now = (c: Clock) => {
  const delta = c.playing ? Math.min(CLOCK_LOOKAHEAD_S, (performance.now() - c.at) / 1000) : 0
  const pos = Math.max(0, c.pos + delta)
  return c.duration > 0 ? Math.min(c.duration, pos) : pos
}

const isActive = (c: Clock) => c.playing || c.buffering

export function youtube(frame: HTMLIFrameElement, clock: Clock, signal: AbortSignal, onChange: (ready: boolean) => void, onError: () => void, ended?: () => void): Player {
  const send = (msg: object) => frame.contentWindow?.postMessage(JSON.stringify({ ...msg, id: 1, channel: 'widget' }), YT_ORIGIN)
  const cmd = (func: string, args: unknown[] = []) => send({ event: 'command', func, args })
  let ready = false
  // как www-widgetapi: «слушаю» — пока плеер не ответит
  const heartbeat = () => window.setInterval(() => send({ event: 'listening' }), 250)
  let hello = heartbeat()
  signal.addEventListener('abort', () => window.clearInterval(hello), { once: true })
  frame.addEventListener('load', () => send({ event: 'listening' }), { signal })
  window.addEventListener('message', (e) => {
    if (e.origin !== YT_ORIGIN || e.source !== frame.contentWindow || typeof e.data !== 'string') return
    let m: { event?: string; info?: Record<string, unknown> | number }
    try {
      m = JSON.parse(e.data)
    } catch {
      return
    }
    if (!m || typeof m !== 'object') return
    // 101 / 150 — владелец запретил встраивание, 100 — ролика нет
    if (m.event === 'onError') {
      window.clearInterval(hello)
      return onError()
    }
    const info = typeof m.info === 'object' && m.info ? m.info : {}
    if (!ready && (m.event === 'onReady' || m.event === 'initialDelivery' ||
      (m.event === 'infoDelivery' && (Number.isFinite(info.currentTime) || Number.isFinite(info.playerState))))) {
      ready = true
      window.clearInterval(hello)
    }
    if (typeof info.currentTime === 'number' && Number.isFinite(info.currentTime)) {
      clock.pos = info.currentTime
      clock.at = performance.now()
    }
    if (typeof info.duration === 'number' && Number.isFinite(info.duration) && info.duration > 0) clock.duration = info.duration
    const state = m.event === 'onStateChange' ? m.info : info.playerState
    if (typeof state === 'number') {
      // Buffers can still be paused, but they must never advance the lyric clock.
      if (state === 0 && ended) return ended()
      const playing = state === 1
      clock.buffering = state === 3
      if (playing !== clock.playing) {
        clock.pos = now(clock)
        clock.at = performance.now()
        clock.playing = playing
      }
    }
    onChange(ready)
  }, { signal })
  return {
    play: () => cmd('playVideo'), pause: () => cmd('pauseVideo'), seek: (s) => cmd('seekTo', [s, true]),
    reconnect() { ready = false; window.clearInterval(hello); hello = heartbeat() },
  }
}

export function soundcloud(frame: HTMLIFrameElement, clock: Clock, signal: AbortSignal, onChange: (ready: boolean) => void, onError: () => void, ended?: () => void): Player {
  let ready = false
  const send = (method: string, value?: unknown) =>
    frame.contentWindow?.postMessage(JSON.stringify(value === undefined ? { method } : { method, value }), SC_ORIGIN)
  const subscribe = () => {
    for (const ev of ['playProgress', 'play', 'pause', 'finish', 'seek']) send('addEventListener', ev)
  }
  window.addEventListener('message', (e) => {
    if (e.origin !== SC_ORIGIN || e.source !== frame.contentWindow) return
    let m: { method?: string; value?: unknown }
    try {
      m = typeof e.data === 'string' ? JSON.parse(e.data) : e.data
    } catch {
      return
    }
    if (!m || typeof m !== 'object') return
    const v = m.value as { currentPosition?: number } | number | null | undefined
    switch (m.method) {
      case 'error':
        return onError()
      case 'ready':
        ready = true
        subscribe()
        send('getDuration')
        break
      case 'getDuration':
        if (typeof v === 'number' && Number.isFinite(v) && v > 0) {
          clock.duration = v / 1000
          // The new document may have announced ready before its iframe load event.
          if (!ready) { ready = true; subscribe() }
        }
        break
      case 'play':
      case 'pause':
      case 'finish':
        if (m.method === 'finish' && ended) return ended()
        clock.pos = now(clock)
        clock.at = performance.now()
        clock.playing = m.method === 'play'
        if (m.method === 'play') send('getDuration')
        break
    }
    if (v && typeof v === 'object' && typeof v.currentPosition === 'number' && Number.isFinite(v.currentPosition)) {
      clock.pos = v.currentPosition / 1000
      clock.at = performance.now()
      if (m.method === 'playProgress') clock.playing = true
    }
    onChange(ready)
  }, { signal })
  return {
    play: () => send('play'), pause: () => send('pause'), seek: (s) => send('seekTo', Math.round(s * 1000)),
    reconnect() { ready = false; send('getDuration') },
  }
}

// ——— текст ———

async function getJson<T>(url: string, signal: AbortSignal): Promise<T | null> {
  const r = await fetch(url, { signal, credentials: 'omit', referrerPolicy: 'no-referrer' })
  if (r.status === 404) return null
  if (!r.ok) throw new Error(`${new URL(url, location.href).host} ${r.status}`)
  return (await r.json()) as T
}

function toLyrics(hit: LrclibHit | null): Lyrics | null {
  if (!hit || hit.instrumental) return null
  if (hit.syncedLyrics) {
    const lines = parseLrc(hit.syncedLyrics)
    if (lines.length) return { kind: 'synced', lines, source: 'lrclib' }
  }
  if (hit.plainLyrics?.trim()) return { kind: 'plain', text: hit.plainLyrics.trim(), source: 'lrclib' }
  return null
}

/** lrclib: точный `/api/get` по каждой паре, потом `/api/search` — лучший по длительности. */
async function fromLrclib(d: ShareData, signal: AbortSignal): Promise<Lyrics | null> {
  const pairs = lyricsPairs(d)
  for (const [artist, title] of pairs) {
    const p = new URLSearchParams({ artist_name: artist, track_name: title })
    if (d.d) p.set('duration', String(d.d))
    const got = toLyrics(await getJson<LrclibHit>(`${LRCLIB}/get?${p}`, signal))
    if (got) return got
  }
  for (const [artist, title] of pairs) {
    const p = new URLSearchParams({ track_name: title, artist_name: artist })
    const hits = (await getJson<LrclibHit[]>(`${LRCLIB}/search?${p}`, signal)) ?? []
    const got = toLyrics(bestHit(hits, d.d))
    if (got) return got
  }
  return null
}

/** Сервер Sonar (тот же домен): свой текст «для всех» → Genius. 429 — как «нет», не долбим. */
async function fromSonar(d: ShareData, signal: AbortSignal): Promise<Lyrics | null> {
  const [a, t] = serverPair(d)
  const p = new URLSearchParams({ a, t })
  const id = d.ids[d.src]
  if (id) p.set('ref', `${d.src}:${id}`)
  const r = await fetch(`/api/public/lyrics?${p}`, { signal, credentials: 'omit' })
  if (r.status === 404 || r.status === 429) return null
  if (!r.ok) throw new Error(`sonar ${r.status}`)
  return fromServer(await r.json())
}

/** Свой срок у каждого шага: сервер ходит в Genius (поиск + страница песни), ему нужно дольше. */
async function withTimeout<T>(ms: number, run: (signal: AbortSignal) => Promise<T>): Promise<T> {
  const ctrl = new AbortController()
  const timer = window.setTimeout(() => ctrl.abort(), ms)
  try {
    return await run(ctrl.signal)
  } finally {
    window.clearTimeout(timer)
  }
}

/** Порядок — `lyricsInOrder`: lrclib → сервер. */
function findLyrics(d: ShareData): Promise<Lyrics> {
  return lyricsInOrder(
    () => withTimeout(LYRICS_TIMEOUT_MS, (signal) => fromLrclib(d, signal)),
    () => withTimeout(SERVER_LYRICS_TIMEOUT_MS, (signal) => fromSonar(d, signal)),
  )
}

// ——— страница ———

export function initTrackPage(): void {
  const root = $(document, '[data-track]')
  const raw = root && $(root, 'script[data-track-strings]')?.textContent
  if (!root || !raw) return
  const s = JSON.parse(raw) as Strings
  const bad = () => {
    $(root, '[data-bad]')!.hidden = false
  }
  // Legacy fragments are postcards only on the bare track page. A short URL
  // always identifies its server record, even when someone appends a fragment.
  if (/^(?:\/(?:en|uk|es|de|pl))?\/t\/?$/.test(location.pathname)) {
    const data = decodeShare(location.hash)
    return data ? show(root, s, data) : bad()
  }
  const route = /^(?:\/(?:en|uk|es|de|pl))?\/t\/([0-9A-Za-z]{7})(?:\/((?:sc|ym|yt|sp):[A-Za-z0-9_-]{1,22}))?\/?$/.exec(location.pathname)
  const code = route && (route[2] ? `p/${route[1]}/track/${route[2]}` : route[1])
  if (!code) return bad()
  // «ссылки нет» (404) и «сервер не ответил» — разные вещи: во втором случае ссылка целая, показываем «обнови»
  const failed = () => {
    const box = $(root, '[data-failed]')!
    $(box, '[data-retry]')!.addEventListener('click', () => location.reload())
    box.hidden = false
  }
  loadShort(code)
    .then((data) => (data ? show(root, s, data) : bad()))
    .catch(failed)
}

/** Данные короткой ссылки с сервера; нет такой (404) — null; сеть, 429 и 5xx — исключение после одного повтора. */
async function loadShort(code: string, retry = true): Promise<ShareData | null> {
  try {
    return await withTimeout(8000, async signal => {
      const r = await fetch(`/api/share/${code}`, { credentials: 'omit', referrerPolicy: 'no-referrer', signal })
      if (r.status === 404 || r.status === 400) return null
      if (!r.ok) throw new Error(String(r.status))
      return normalize({ ...(await r.json()), v: SHARE_VERSION })
    })
  } catch (err) {
    if (!retry) throw err
    await new Promise((done) => window.setTimeout(done, 1500))
    return loadShort(code, false)
  }
}

function show(root: HTMLElement, s: Strings, data: ShareData): void {
  $(root, '[data-body]')!.hidden = false
  document.title = `${data.t}${data.a ? ` — ${data.a}` : ''} · Sonar`

  // шапка
  $(root, '[data-title]')!.textContent = data.t
  $(root, '[data-artist]')!.textContent = data.a
  $(root, '[data-dur]')!.textContent = data.d ? formatTime(data.d) : ''
  const cover = $<HTMLImageElement>(root, '[data-cover]')!
  const src = coverUrl(data)
  if (src) {
    cover.addEventListener('load', () => {
      cover.classList.add('is-loaded')
      $(root, '.cover__ph')?.remove()
    })
    cover.addEventListener('error', () => (cover.hidden = true))
    cover.hidden = false
    cover.src = src
    // та же обложка — размытым фоном сверху
    const back = $<HTMLImageElement>(document, '[data-backdrop]')
    if (back) {
      back.addEventListener('load', () => back.classList.add('is-loaded'))
      back.hidden = false
      back.src = src
    }
  }

  // кто поделился (если вошёл в аккаунт); вместо аватара — первая буква ника (как в списке `p.astro`)
  if (data.by) {
    $(root, '[data-by-av]')!.textContent = data.by[0]
    $(root, '[data-by-text]')!.textContent = s.by.replace('{nick}', `@${data.by}`)
    $(root, '[data-by]')!.hidden = false
  }

  // где послушать: найденные — первыми
  const list = $(root, '[data-links]')!
  for (const link of serviceLinks(data)) {
    const li = $(list, `[data-service="${link.service}"]`)
    if (!li) continue
    const a = $<HTMLAnchorElement>(li, 'a')!
    a.href = link.href
    a.setAttribute('aria-label', `${s.names[link.service]} — ${link.direct ? s.direct : s.search}`)
    $(li, '[data-kind]')!.textContent = link.direct ? s.direct : s.search
    li.classList.toggle('is-direct', link.direct)
    list.append(li)
  }

  // Только явный клик: не перехватываем просмотр страницы и не угадываем, установлен ли Sonar.
  const open = $<HTMLAnchorElement>(root, '[data-open]')!
  const platform = browserPlatform(navigator.userAgent, navigator.maxTouchPoints)
  const app = appLink(data)
  if (!platform) {
    // На неподдерживаемой платформе основной путь — сервисы и доступный предпросмотр.
    // Ссылку на все сборки оставляем только в самостоятельном блоке внизу.
    $(root, '[data-unsupported]')!.hidden = false
    $(root, '[data-actions] [data-install]')!.hidden = true
    $(root, '.hero')!.after($(root, '[data-where]')!)
  } else {
    for (const link of root.querySelectorAll<HTMLAnchorElement>('[data-install]')) link.hash = platform
  }
  if (platform && app) {
    open.href = app
    open.hidden = false
    open.addEventListener('click', () => {
      if (preview) record('handoff')
      stopPreview()
      $(root, '[data-open-help]')!.hidden = false
    })
  }

  // текст
  const state = $(root, '[data-lyrics-state]')!
  const linesEl = $<HTMLOListElement>(root, '[data-lines]')!
  const credit = $(root, '[data-credit]')!
  let lines: LrcLine[] = []
  let current = -2
  let player: Player | null = null
  const clock: Clock = { pos: 0, at: 0, playing: false, buffering: false, duration: data.d ?? 0 }
  state.textContent = s.lyricsLoading
  findLyrics(data)
    .then((ly) => {
      if (ly.kind === 'synced') {
        lines = ly.lines
        state.textContent = ''
        linesEl.replaceChildren(
          ...lines.map((l, i) => {
            const li = document.createElement('li')
            if (!l.text) {
              li.textContent = '♪'
              li.classList.add('is-gap')
              return li
            }
            const line = document.createElement('button')
            line.type = 'button'
            line.className = 'lyric-line'
            line.dataset.i = String(i)
            line.disabled = live.hidden
            line.textContent = l.text
            li.append(line)
            return li
          }),
        )
        linesEl.hidden = false
        setLyricSeek(!live.hidden)
      } else if (ly.kind === 'plain') {
        state.textContent = s.lyricsPlain
        const plain = $(root, '[data-plain]')!
        plain.textContent = ly.text
        plain.hidden = false
      } else state.textContent = s.lyricsNone
      if (ly.kind !== 'none') {
        credit.textContent = s.credit[ly.source]
        credit.hidden = false
      }
    })
    .catch(() => (state.textContent = s.lyricsError))

  function setLyricSeek(ready: boolean) {
    linesEl.classList.toggle('is-live', ready)
    linesEl.querySelectorAll<HTMLButtonElement>('button[data-i]').forEach((line) => { line.disabled = !ready })
  }

  linesEl.addEventListener('click', (e) => {
    const line = (e.target as HTMLElement).closest<HTMLButtonElement>('button[data-i]')
    if (!line || line.disabled || !player) return
    const at = lines[Number(line.dataset.i)]?.at
    if (at === undefined) return
    record('lyric-seek-play')
    player.seek(at)
    clock.pos = at
    clock.at = performance.now()
    player.play()
    render()
  })

  // плеер
  const listen = $<HTMLButtonElement>(root, '[data-listen]')!
  const listenLabel = $(listen, '[data-listen-label]')!
  // встройки нет или сервис запретил — «Слушать» ведёт к кнопкам сервисов
  let noEmbed = !embedUrl(data, location.origin)
  listen.hidden = noEmbed
  if (open.hidden) listen.classList.add('btn--primary')
  const toServices = () => $(root, '[data-where]')!.scrollIntoView({ behavior: 'smooth', block: 'start' })
  const live = $(root, '[data-live]')!
  const toggle = $<HTMLButtonElement>(root, '[data-toggle]')!
  const seek = $<HTMLInputElement>(root, '[data-seek]')!
  const nowEl = $(root, '[data-now]')!
  const totalEl = $(root, '[data-total]')!
  const frameBox = $(root, '[data-frame]')!
  let dragging = false
  let preview: AbortController | null = null
  let animation: number | null = null
  let heldForSample = false
  const debugEmbed = new URLSearchParams(location.search).get('debug') === '1'
  type Phase = 'connecting' | 'ready' | 'playing' | 'buffering' | 'idle' | 'provider-error' | 'ready-timeout'
    | 'position-stale' | 'position-fresh' | 'handoff' | 'pagehide' | 'request-play' | 'request-pause' | 'request-seek' | 'lyric-seek-play'
  const events: { ms: number; phase: Phase; positionMs: number }[] = []
  const debugStart = performance.now()
  function record(phase: Phase) {
    if (!debugEmbed) return
    const event = { ms: Math.round(performance.now() - debugStart), phase, positionMs: Math.round(now(clock) * 1000) }
    if (events.length === MAX_DEBUG_EVENTS) events.shift()
    events.push(event)
    console.debug('[Sonar preview]', event)
  }
  if (debugEmbed) {
    const panel = $(root, '[data-preview-debug]')
    const copy = $(root, '[data-preview-debug-copy]')
    const output = $<HTMLTextAreaElement>(root, '[data-preview-debug-output]')
    const copied = $(root, '[data-preview-debug-status]')
    if (panel && copy && output) {
      panel.hidden = false
      copy.addEventListener('click', async () => {
        // Only relative times, fixed phase names and provider type; never serialize the share.
        const text = JSON.stringify({ schema: 1, provider: data.play ?? null, events }, null, 2)
        if (copied) copied.textContent = ''
        output.value = text
        try {
          if (!navigator.clipboard?.writeText) throw new Error('clipboard unavailable')
          await navigator.clipboard.writeText(text)
          output.hidden = true
          if (copied) copied.textContent = copied.dataset.copied ?? ''
        } catch {
          output.hidden = false
          output.focus()
          output.select()
        }
      })
    }
  }

  if (noEmbed) {
    $(root, '[data-start]')!.hidden = true
    const note = $(root, '[data-noplayer]')!
    note.textContent = s.noPlayer
    note.hidden = false
  }

  function scrollTo(i: number) {
    const li = linesEl.children[i] as HTMLElement | undefined
    if (!li) return
    linesEl.scrollTo({ top: li.offsetTop - linesEl.clientHeight / 2 + li.clientHeight / 2 })
  }

  function render() {
    const t = now(clock)
    seek.max = String(clock.duration || 0)
    if (!dragging) {
      seek.value = String(t)
      nowEl.textContent = formatTime(t)
    }
    totalEl.textContent = formatTime(clock.duration)
    toggle.classList.toggle('is-playing', isActive(clock))
    toggle.setAttribute('aria-label', isActive(clock) ? s.pause : s.play)
    if (player) {
      listen.classList.toggle('is-playing', isActive(clock))
      listenLabel.textContent = isActive(clock) ? s.pause : s.play
    }
    if (!lines.length) return
    const i = lineAt(lines, t)
    if (i === current) return
    for (const [j, li] of Array.from(linesEl.children).entries()) {
      li.classList.toggle('is-now', j === i)
      li.classList.toggle('is-past', j < i)
    }
    current = i
    if (i >= 0 && !linesEl.querySelector('.lyric-line:focus-visible')) scrollTo(i)
  }

  function frame() {
    animation = null
    if (!preview || !clock.playing) return
    render()
    // A fresh sample will start the loop again; do not burn frames on a held clock.
    if (clock.duration > 0 && now(clock) >= clock.duration) return
    if (performance.now() - clock.at < CLOCK_LOOKAHEAD_S * 1000) animation = requestAnimationFrame(frame)
    else if (!heldForSample) { heldForSample = true; record('position-stale') }
  }

  // Removing the frame also stops an embed that has not accepted messages yet.
  // Never resume automatically if the browser declines to open the native app.
  function stopPreview() {
    if (!preview) return
    preview.abort()
    preview = null
    if (animation !== null) cancelAnimationFrame(animation)
    animation = null
    heldForSample = false
    frameBox.replaceChildren()
    frameBox.hidden = true
    player = null
    Object.assign(clock, { pos: 0, at: 0, playing: false, buffering: false, duration: data.d ?? 0 })
    dragging = false
    current = -2
    for (const li of Array.from(linesEl.children)) li.classList.remove('is-now', 'is-past')
    live.hidden = true
    setLyricSeek(false)
    $(root, '[data-via]')!.hidden = true
    $(root, '[data-start]')!.hidden = noEmbed
    listen.hidden = noEmbed
    listen.disabled = false
    listen.classList.remove('is-playing')
    listenLabel.textContent = s.play
  }

  function togglePreview() {
    if (!player) return
    if (isActive(clock)) { record('request-pause'); player.pause() }
    else { record('request-play'); player.play() }
  }

  listen.addEventListener('click', () => {
    $(root, '[data-open-help]')!.hidden = true
    if (player) return togglePreview()
    const kind = data.play
    const url = embedUrl(data, location.origin)
    if (noEmbed || !kind || !url) return toServices()
    listen.disabled = true
    listenLabel.textContent = s.loading
    $(root, '[data-player]')!.scrollIntoView({ behavior: 'smooth', block: 'nearest' })
    const iframe = document.createElement('iframe')
    iframe.allow = 'autoplay; encrypted-media'
    iframe.title = s.via[kind]
    iframe.referrerPolicy = 'strict-origin-when-cross-origin'
    frameBox.dataset.kind = kind
    const session = new AbortController()
    preview = session
    const note = $(root, '[data-noplayer]')!
    note.hidden = true
    let lastPhase: Phase | undefined
    const debugPhase = (phase: Phase) => {
      if (!debugEmbed || phase === lastPhase) return
      lastPhase = phase
      record(phase)
    }
    debugPhase('connecting')
    function fail(unavailable: boolean) {
      if (preview !== session) return
      // An explicit provider error disables the embed; silence still allows a manual retry.
      debugPhase(unavailable ? 'provider-error' : 'ready-timeout')
      noEmbed = unavailable
      stopPreview()
      note.textContent = unavailable ? s.embedError : s.embedTimeout
      note.hidden = false
    }
    const startTimer = () => window.setTimeout(() => fail(false), EMBED_READY_TIMEOUT_MS)
    let timer = startTimer()
    const clearReadyTimer = () => window.clearTimeout(timer)
    session.signal.addEventListener('abort', clearReadyTimer, { once: true })
    player = (kind === 'yt' ? youtube : soundcloud)(iframe, clock, session.signal, (ready) => {
      if (preview !== session || !ready) return
      if (live.hidden) {
        debugPhase('ready')
        clearReadyTimer()
        $(root, '[data-start]')!.hidden = true
        listen.disabled = false
        live.hidden = false
        setLyricSeek(true)
      }
      if (heldForSample && (!clock.playing || performance.now() - clock.at < CLOCK_LOOKAHEAD_S * 1000)) {
        if (clock.playing) record('position-fresh')
        heldForSample = false
      }
      debugPhase(clock.buffering ? 'buffering' : clock.playing ? 'playing' : 'idle')
      render()
      if (clock.playing && animation === null) animation = requestAnimationFrame(frame)
    }, () => fail(true))
    let loadedOnce = false
    iframe.addEventListener('load', () => {
      // The first ready can arrive before the first load. Never invalidate that handshake.
      if (!loadedOnce) { loadedOnce = true; return }
      // A subsequent navigation retains the WindowProxy, not the widget's old subscriptions.
      Object.assign(clock, { pos: 0, at: 0, playing: false, buffering: false, duration: data.d ?? 0 })
      if (animation !== null) cancelAnimationFrame(animation)
      animation = null
      heldForSample = false
      dragging = false
      listen.disabled = true
      listen.classList.remove('is-playing')
      listenLabel.textContent = s.loading
      live.hidden = true
      setLyricSeek(false)
      clearReadyTimer()
      timer = startTimer()
      debugPhase('connecting')
      player?.reconnect()
    }, { signal: session.signal })
    // Assign before attachment: the first observed load is the actual provider, not about:blank.
    iframe.src = url
    frameBox.replaceChildren(iframe)
    frameBox.hidden = false
    const via = $(root, '[data-via]')!
    via.textContent = s.via[kind]
    via.hidden = false
  })

  toggle.addEventListener('click', togglePreview)
  seek.addEventListener('input', () => {
    dragging = true
    nowEl.textContent = formatTime(Number(seek.value))
  })
  seek.addEventListener('change', () => {
    dragging = false
    const at = Number(seek.value)
    if (player) record('request-seek')
    player?.seek(at)
    clock.pos = at
    clock.at = performance.now()
    render()
  })

  window.addEventListener('pagehide', () => {
    if (preview) record('pagehide')
    stopPreview()
  })

  // ссылку поменяли прямо на странице (вставили другую) — проще перечитать
  window.addEventListener('hashchange', () => location.reload())
}
