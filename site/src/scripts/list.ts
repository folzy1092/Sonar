// Живая часть /p/<код>: снимок плейлиста или альбома с сервера → шапка с коллажем и строки треков. Каждая строка —
// короткая ссылка на трек из опубликованного снимка, там плеер, текст и кнопки сервисов. Чистая логика — `lib/list-page.ts`.
import { browserPlatform } from '../lib/account-download'
import { pluralForm } from '../i18n/plural'
import { collage, listAppLink, listCode, listFailure, parseList, trackHref, trackShare, type ListSnapshot } from '../lib/list-page'
import { soundcloud, youtube } from './track'
import { embedUrl, serviceLinks, formatTime } from '../lib/track-page'

interface Strings {
  lang: string
  eyebrow: { playlist: string; album: string }
  by: { playlist: string; album: string }
  play: string
  pause: string
  unavailable: string
  timeout: string
  tracksForms: string
  partial: string
  openTrack: string
  copied: string
  copyManual: string
}

/** Каскад строк — только первые, дальше всё появляется сразу: длинный список не должен «течь» секундами. */
const CASCADE_MAX = 16
const $ = <T extends Element = HTMLElement>(root: ParentNode, sel: string) => root.querySelector<T>(sel)

export function initListPage(): void {
  const root = $(document, '[data-list]')
  const raw = root && $(root, 'script[data-list-strings]')?.textContent
  if (!root || !raw) return
  const s = JSON.parse(raw) as Strings
  const bad = $(root, '[data-bad]')!
  const code = listCode(location.pathname)
  if (!code) {
    bad.hidden = false
    return
  }
  const loading = $(root, '[data-loading]')!
  const failed = $(root, '[data-failed]')!
  const retry = $<HTMLButtonElement>(root, '[data-retry]')!
  const denied = root.querySelectorAll<HTMLElement>('[data-denied]')
  const recheck = $<HTMLButtonElement>(root, '[data-recheck]')!
  const placeholder = $(root, '[data-body]')!.cloneNode(true) as HTMLElement
  // При возврате из кеша страницы вступительная анимация уже прошла.
  for (const block of placeholder.querySelectorAll('[data-reveal]')) block.removeAttribute('data-reveal')
  // Доступ мог измениться между выдачей HTML с Open Graph и загрузкой снимка.
  const clearSummary = () => {
    document.title = s.eyebrow.playlist
    for (const meta of document.querySelectorAll(
      'meta[property="og:title"], meta[property="og:description"], meta[property="og:image"], meta[name="description"]',
    )) meta.setAttribute('content', '')
  }
  let dispose = () => {}
  const resetSnapshot = () => {
    dispose()
    dispose = () => {}
    $(root, '[data-body]')!.replaceWith(placeholder.cloneNode(true))
    const background = $(document, '[data-backdrop]')
    if (background) {
      background.hidden = true
      background.removeAttribute('src')
      background.classList.remove('is-loaded')
    }
    clearSummary()
  }
  let revision = 0
  const attempt = async () => {
    const current = revision
    if (retry.disabled) return
    retry.disabled = true
    for (const state of denied) state.hidden = true
    bad.hidden = true
    failed.hidden = true
    loading.hidden = false
    try {
      const data = await load(code)
      if (revision !== current) return
      if (typeof data !== 'string') {
        const leave = show(root, s, data, code)
        const cancel = watchAccess(code, () => {
          resetSnapshot()
          void attempt()
        })
        dispose = () => { cancel(); leave() }
        return
      }
      clearSummary()
      if (data === 'missing') bad.hidden = false
      else if (data === 'retry') failed.hidden = false
      else $(root, `[data-denied="${data}"]`)!.hidden = false
    } catch {
      if (revision === current) {
        clearSummary()
        failed.hidden = false
      }
    } finally {
      if (revision === current) {
        loading.hidden = true
        retry.disabled = false
      }
    }
  }
  retry.addEventListener('click', attempt)
  recheck.addEventListener('click', attempt)
  // Страницу могут вернуть кнопкой «Назад» уже после закрытия ссылки.
  // Убираем снимок до заморозки, а при восстановлении проверяем доступ заново.
  window.addEventListener('pagehide', event => {
    if (!event.persisted) return dispose()
    revision++
    retry.disabled = false
    resetSnapshot()
  })
  window.addEventListener('pageshow', event => { if (event.persisted) void attempt() })
  void attempt()
}

// Успешная проверка не перерисовывает подборку и не затрагивает текущий виджет.
function watchAccess(code: string, revoke: () => void): () => void {
  const interval = 60_000
  let nextAllowed = 0
  let busy = false
  let timer: number
  const lifetime = new AbortController()
  function cancel() {
    lifetime.abort()
    window.clearTimeout(timer)
  }
  function schedule() {
    window.clearTimeout(timer)
    if (document.hidden || busy || lifetime.signal.aborted) return
    timer = window.setTimeout(check, Math.max(0, nextAllowed - Date.now()))
  }
  async function check() {
    if (document.hidden || lifetime.signal.aborted) return
    busy = true
    nextAllowed = Date.now() + interval
    const request = new AbortController()
    const abort = () => request.abort()
    const timeout = window.setTimeout(abort, 8000)
    lifetime.signal.addEventListener('abort', abort)
    try {
      const response = await fetch(`/api/share/p/${code}`, {
        method: 'HEAD', credentials: 'omit', referrerPolicy: 'no-referrer', cache: 'no-store', signal: request.signal,
      })
      if (lifetime.signal.aborted) return
      if (response.status === 405) cancel()
      else if ([401, 403, 404, 410].includes(response.status)) revoke()
    } catch {
      // Сбой сети не означает, что доступ отозван.
    } finally {
      window.clearTimeout(timeout)
      lifetime.signal.removeEventListener('abort', abort)
      busy = false
      schedule()
    }
  }
  document.addEventListener('visibilitychange', schedule, { signal: lifetime.signal })
  if (!document.hidden) timer = window.setTimeout(check, interval)
  return cancel
}

async function load(code: string): Promise<ListSnapshot | ReturnType<typeof listFailure>> {
  const request = new AbortController()
  const timeout = window.setTimeout(() => request.abort(), 8000)
  try {
    const r = await fetch(`/api/share/p/${code}`, {
      credentials: 'omit', cache: 'no-store', referrerPolicy: 'no-referrer', signal: request.signal,
    })
    if (!r.ok) return listFailure(r.status, await r.json().catch(() => null))
    const data = parseList(await r.json())
    if (!data) throw new Error('invalid share response')
    return data
  } finally {
    window.clearTimeout(timeout)
  }
}

function img(src: string, cls: string, onLoad?: () => void): HTMLImageElement {
  const el = document.createElement('img')
  el.className = cls
  el.alt = ''
  el.decoding = 'async'
  el.loading = 'lazy'
  el.referrerPolicy = 'no-referrer'
  el.addEventListener('load', () => {
    el.classList.add('is-loaded')
    onLoad?.()
  })
  el.addEventListener('error', () => el.remove())
  el.src = src
  return el
}

function header(root: HTMLElement, s: Strings, data: ListSnapshot): void {
  $(root, '[data-eyebrow]')!.textContent = s.eyebrow[data.kind]
  $(root, '[data-title]')!.textContent = data.name
  const artist = $(root, '[data-artist]')!
  artist.textContent = data.artist ?? ''
  artist.hidden = !data.artist
  const count = `${data.total} ${pluralForm(s.lang, data.total, s.tracksForms)}`
  const shown = data.total > data.tracks.length ? s.partial.replace('{n}', String(data.tracks.length)) : ''
  $(root, '[data-count]')!.textContent = shown ? `${count} · ${shown}` : count

  const covers = collage(data)
  const box = $(root, '[data-cover-box]')!
  box.classList.toggle('is-grid', covers.length === 4)
  box.append(...covers.map((c) => img(c, 'cover__img', () => $(box, '.cover__ph')?.remove())))
  // первая обложка — размытым фоном сверху, как у трека
  const back = $<HTMLImageElement>(document, '[data-backdrop]')
  if (back && covers[0]) {
    back.addEventListener('load', () => back.classList.add('is-loaded'))
    back.hidden = false
    back.src = covers[0]
  }

  if (data.by) {
    $(root, '[data-by-av]')!.textContent = data.by[0]
    $(root, '[data-by-text]')!.textContent = s.by[data.kind].replace('{nick}', `@${data.by}`)
    $(root, '[data-by]')!.hidden = false
  }
}

function rows(root: HTMLElement, s: Strings, data: ListSnapshot, code: string): void {
  const list = $<HTMLOListElement>(root, '[data-rows]')!
  list.replaceChildren(
    ...data.tracks.map((t, i) => {
      const li = document.createElement('li')
      if (i < CASCADE_MAX) li.style.setProperty('--i', String(i))
      else li.classList.add('is-late')
      const a = document.createElement('a')
      a.className = 'row'
      a.href = trackHref(t, s.lang, data.by, code)
      a.setAttribute('aria-label', `${s.openTrack}: ${t.title}${t.artist ? ` — ${t.artist}` : ''}`)
      const num = document.createElement('span')
      num.className = 'row__num'
      num.textContent = String(i + 1)
      const art = document.createElement('span')
      art.className = 'row__art'
      if (t.cover) art.append(img(t.cover, 'row__img'))
      const meta = document.createElement('span')
      meta.className = 'row__meta'
      const title = document.createElement('span')
      title.className = 'row__title'
      title.textContent = t.title
      const artist = document.createElement('span')
      artist.className = 'row__artist'
      artist.textContent = t.artist
      meta.append(title, artist)
      const dur = document.createElement('span')
      dur.className = 'row__dur'
      dur.textContent = t.duration ? formatTime(t.duration) : ''
      a.append(num, art, meta, dur)
      li.append(a)
      return li
    }),
  )
}

/** «Открыть в Sonar» — по нажатию на поддерживаемой платформе. */
function openInApp(root: HTMLElement, s: Strings, code: string): void {
  const platform = browserPlatform(navigator.userAgent, navigator.maxTouchPoints)
  const open = $<HTMLAnchorElement>(root, '[data-open]')!
  if (platform) {
    for (const link of root.querySelectorAll<HTMLAnchorElement>('[data-install]')) link.hash = platform
    open.href = listAppLink(code)
    open.hidden = false
    open.addEventListener('click', () => { $(root, '[data-open-help]')!.hidden = false })
  }
  // Никакого автоматического запуска. Копируем только собственную страницу, без query/hash.
  const copy = $<HTMLButtonElement>(root, '[data-copy]')!
  const manual = $<HTMLInputElement>(root, '[data-copy-url]')!
  const status = $(root, '[data-copy-status]')!
  const url = `${location.origin}${location.pathname}`
  manual.value = url
  copy.addEventListener('click', async () => {
    try {
      await navigator.clipboard.writeText(url)
      if (!copy.isConnected) return
      manual.hidden = true
      status.textContent = s.copied
    } catch {
      if (!copy.isConnected) return
      manual.hidden = false
      manual.focus()
      manual.select()
      status.textContent = s.copyManual
    }
  })
}

// Один официальный виджет за раз. Только явное действие начинает сеанс.
function playlistPlayer(root: HTMLElement, s: Strings, data: ListSnapshot, code: string): () => void {
  const button = $<HTMLButtonElement>(root, '[data-listen]')!
  const panel = $(root, '[data-playlist-player]')!
  const box = $(panel, '[data-frame]')!
  const notice = $(panel, '[data-notice]')!
  const next = $<HTMLButtonElement>(panel, '[data-next]')!
  const service = $<HTMLAnchorElement>(panel, '[data-service]')!
  const page = $<HTMLAnchorElement>(panel, '[data-track-page]')!
  let index = 0
  let stop = () => {}
  let toggle: (() => void) | undefined
  function select(i: number) {
    stop()
    index = i
    const t = data.tracks[i]
    const d = trackShare(t, data.by)
    const link = serviceLinks(d).find(l => l.service === t.service)!
    service.href = link.href
    page.href = trackHref(t, s.lang, data.by, code)
    panel.hidden = false
    next.disabled = i + 1 >= data.tracks.length
    $(panel, '[data-playing]')!.textContent = [i + 1 + ' / ' + data.tracks.length, t.artist, t.title].filter(Boolean).join(' · ')
    // У снимка SC неизвестна длина доступного фрагмента. Доступ определяет сам виджет.
    const url = embedUrl(t.service === 'sc' ? { ...d, play: 'sc' } : d, location.origin)
    if (!url) {
      notice.textContent = s.unavailable
      service.focus()
      return
    }
    const frame = document.createElement('iframe')
    frame.title = t.title
    frame.allow = 'autoplay; encrypted-media'
    frame.referrerPolicy = 'strict-origin-when-cross-origin'
    if (t.service === 'yt') frame.dataset.video = ''
    frame.height = '166'
    const session = new AbortController()
    const clock = { pos: 0, at: performance.now(), playing: false, buffering: false, duration: 0 }
    const timer = window.setTimeout(() => { notice.textContent = s.timeout }, 12000)
    stop = () => {
      session.abort()
      clearTimeout(timer)
      box.replaceChildren()
      button.textContent = s.play
      notice.textContent = ''
      toggle = undefined
    }
    const failed = () => { stop(); notice.textContent = s.unavailable }
    const ended = () => {
      if (!next.disabled) select(i + 1)
      else { stop(); panel.hidden = true; index = 0 }
    }
    const connect = t.service === 'yt' ? youtube : soundcloud
    const player = connect(frame, clock, session.signal, ready => {
      if (ready) { clearTimeout(timer); notice.textContent = '' }
      button.textContent = clock.playing || clock.buffering ? s.pause : s.play
    }, failed, ended)
    toggle = () => clock.playing || clock.buffering ? player.pause() : player.play()
    frame.addEventListener('error', failed, { signal: session.signal })
    frame.src = url
    box.replaceChildren(frame)
  }
  button.addEventListener('click', () => {
    if (toggle) toggle()
    else select(index)
  })
  next.addEventListener('click', () => { if (!next.disabled) select(index + 1) })
  const leave = () => { stop(); panel.hidden = true }
  $(root, '[data-open]')!.addEventListener('click', leave)
  return leave
}

function show(root: HTMLElement, s: Strings, data: ListSnapshot, code: string): () => void {
  $(root, '[data-body]')!.hidden = false
  document.title = `${data.name}${data.artist ? ` — ${data.artist}` : ''} · Sonar`
  header(root, s, data)
  rows(root, s, data, code)
  openInApp(root, s, code)
  return playlistPlayer(root, s, data, code)
}
