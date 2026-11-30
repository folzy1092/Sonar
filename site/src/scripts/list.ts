// Живая часть /p/<код>: снимок плейлиста или альбома с сервера → шапка с коллажем и строки треков. Каждая строка —
// ссылка на страницу трека (`/t/#…`), там плеер, текст и кнопки сервисов. Чистая логика — `lib/list-page.ts`.
import { pluralForm } from '../i18n/plural'
import { collage, listAppLink, listCode, parseList, trackHref, type ListSnapshot } from '../lib/list-page'
import { formatTime } from '../lib/track-page'

interface Strings {
  lang: string
  eyebrow: { playlist: string; album: string }
  by: { playlist: string; album: string }
  tracksForms: string
  partial: string
}

/** Каскад строк — только первые, дальше всё появляется сразу: длинный список не должен «течь» секундами. */
const CASCADE_MAX = 16
const $ = <T extends Element = HTMLElement>(root: ParentNode, sel: string) => root.querySelector<T>(sel)

export function initListPage(): void {
  const root = $(document, '[data-list]')
  const raw = root && $(root, 'script[data-list-strings]')?.textContent
  if (!root || !raw) return
  const s = JSON.parse(raw) as Strings
  const bad = () => {
    $(root, '[data-bad]')!.hidden = false
  }
  const code = listCode(location.pathname)
  if (!code) return bad()
  load(code)
    .then((data) => (data ? show(root, s, data, code) : bad()))
    .catch(bad)
}

async function load(code: string): Promise<ListSnapshot | null> {
  const r = await fetch(`/api/share/p/${code}`, { credentials: 'omit', referrerPolicy: 'no-referrer' })
  if (!r.ok) return null
  return parseList(await r.json())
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

function rows(root: HTMLElement, s: Strings, data: ListSnapshot): void {
  const list = $<HTMLOListElement>(root, '[data-rows]')!
  list.replaceChildren(
    ...data.tracks.map((t, i) => {
      const li = document.createElement('li')
      if (i < CASCADE_MAX) li.style.setProperty('--i', String(i))
      else li.classList.add('is-late')
      const a = document.createElement('a')
      a.className = 'row'
      a.href = trackHref(t, s.lang, data.by)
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

/** «Открыть в Sonar» — только где схема sonar:// есть (iPhone). Автопереход — один на вкладку, тот же ключ, что у
 *  трека: из строки плейлиста на страницу трека телефон второй раз в приложение не выкинет. */
function openInApp(root: HTMLElement, code: string): void {
  const ios = /iPhone|iPad|iPod/.test(navigator.userAgent) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1)
  if (!ios) return
  const app = listAppLink(code)
  const open = $<HTMLAnchorElement>(root, '[data-open]')!
  open.href = app
  open.hidden = false
  try {
    if (sessionStorage.getItem('sonar-open')) return
    sessionStorage.setItem('sonar-open', '1')
    window.setTimeout(() => {
      if (document.visibilityState === 'visible') location.href = app
    }, 400)
  } catch {
    /* хранилище закрыто — без автоперехода, кнопка есть */
  }
}

function show(root: HTMLElement, s: Strings, data: ListSnapshot, code: string): void {
  $(root, '[data-body]')!.hidden = false
  document.title = `${data.name}${data.artist ? ` — ${data.artist}` : ''} · Sonar`
  header(root, s, data)
  rows(root, s, data)
  openInApp(root, code)
}
