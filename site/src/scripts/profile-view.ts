// Публичный профиль `/@username` (docs/SITE_PROFILE.md §2, COMMUNITY Э5): страница слушателя, главное в ней — музыка.
// Шапка на всю ширину на размытой обложке того, что играет: аватар (или коллаж обложек), имя, `@ник · №`, значок Deep;
// справа — «Сейчас слушает» с бегущей полоской. Ниже — «Как слушает»: четыре цифры и ритм за 30 дней, топ недели
// с номерами, исполнители ровными плитками с долей, витрина, плейлисты, Любимые, друзья. Пустой или скрытый раздел
// не рисуется вовсе; «Скачать» и слоган — в подвале сайта, на чужом профиле их не повторяем.
// Всё из сервера кладётся через textContent и https-картинки (`safeImage` в lib/profile.ts), разметку из данных не собираем.
import { accentCss, pickAccent } from '../lib/cover-accent'
import { href, useT, type Lang } from '../i18n'
import {
  agoParts,
  artistShares,
  formatDuration,
  hasContent,
  listenParts,
  livePosition,
  profileCovers,
  rhythmSummary,
  SECTIONS,
  trackHref,
  type LastPlayed,
  type LiveTrack,
  type ProfileStats,
  type PublicPlaylist,
  type ProfileLink,
  type ProfileLook,
  type PublicProfile,
  type PublicTrack,
  type RankedTrack,
  type ShowcaseItem,
  type TopArtist,
} from '../lib/profile'

type T = ReturnType<typeof useT>
const STREAK_MIN = 2
const EQ_BARS = 4
const COLLAGE = 4
const TICK_MS = 1000

function el<K extends keyof HTMLElementTagNameMap>(tag: K, cls: string, text?: string): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag)
  node.className = cls
  if (text !== undefined) node.textContent = text
  return node
}

function image(url: string, cls: string): HTMLImageElement {
  const img = el('img', cls)
  img.alt = ''
  img.decoding = 'async'
  img.referrerPolicy = 'no-referrer'
  img.addEventListener('error', () => img.remove(), { once: true })
  img.addEventListener('load', () => img.classList.add('is-loaded'), { once: true })
  img.src = url
  return img
}

const SVG_NS = 'http://www.w3.org/2000/svg'

/** Нейтральная заглушка без букв: нота на плашке. */
function noteIcon(): SVGElement {
  const svg = document.createElementNS(SVG_NS, 'svg')
  svg.setAttribute('viewBox', '0 0 24 24')
  svg.setAttribute('class', 'pf-cover__note')
  svg.setAttribute('aria-hidden', 'true')
  for (const [tag, attrs] of [
    ['path', { d: 'M9 18V5l12-2v13' }],
    ['circle', { cx: '6', cy: '18', r: '3' }],
    ['circle', { cx: '18', cy: '16', r: '3' }],
  ] as const) {
    const part = document.createElementNS(SVG_NS, tag)
    for (const [k, v] of Object.entries(attrs)) part.setAttribute(k, v)
    svg.append(part)
  }
  return svg
}

/** Обложка. Пока картинки нет (или она битая) виден запасной вид: `label` с текстом — его первая буква (аватар, трек),
 *  пустая строка — значок ноты без букв (плейлисты, витрина), `null` — просто плашка (ячейка коллажа). */
function cover(url: string | null, label: string | null, cls = 'pf-cover'): HTMLElement {
  const box = el('div', cls)
  if (label !== null) {
    const letter = label.trim()[0]
    const ph = el('span', 'pf-cover__ph')
    if (letter) ph.textContent = letter.toUpperCase()
    else ph.append(noteIcon())
    box.append(ph)
  }
  if (!url) return box
  const img = image(url, 'pf-cover__img')
  img.loading = 'lazy'
  box.append(img)
  return box
}

/** Коллаж 2×2 из первых четырёх обложек; меньше четырёх — одна первая обложка. Углы ячеек без букв. */
function collageOf(urls: readonly string[], label: string, cls: string): HTMLElement {
  if (urls.length < COLLAGE) return cover(urls[0] ?? null, label, cls)
  const box = el('div', `${cls} pf-collage`)
  for (const url of urls.slice(0, COLLAGE)) box.append(cover(url, null, 'pf-cover pf-cover--cell'))
  return box
}

/** Строка трека ведёт на его страницу (`/t/#…`), если сервис и id известны; иначе — просто блок. */
function linkOrBox(cls: string, link: string | null, title: string): HTMLElement {
  if (!link) return el('div', cls)
  const a = el('a', cls)
  a.href = link
  a.title = title
  return a
}

function section(title: string, meta?: string): HTMLElement {
  const sec = el('section', 'pf-sec')
  const head = el('header', 'pf-sec__head')
  head.append(el('h2', 'pf-sec__title', title))
  if (meta) head.append(el('span', 'pf-sec__meta', meta))
  sec.append(head)
  return sec
}

/** Заголовок раздела с числом в скобках: «Друзья (12)». */
function withCount(title: string, n: number, lang: Lang): string {
  return `${title} (${new Intl.NumberFormat(lang).format(n)})`
}

// ——— шапка ———

function sinceText(t: T, lang: Lang, p: PublicProfile): string {
  if (!p.createdAt) return ''
  const date = new Intl.DateTimeFormat(lang, { dateStyle: 'long' }).format(new Date(p.createdAt))
  return t.t('В Sonar с {date}', { date }).replace(/^./, (c) => c.toLowerCase())
}

/** Длина имени в знаках для подбора кегля (`--len` в profile.css): короткое имя крупно, длинное — мельче, чтобы
 *  стоять в одну строку по ширине шапки. Не меньше трёх, иначе у ника из пары букв кегль уйдёт в потолок. */
function nameLength(name: string): number {
  return Math.max(3, [...name].length)
}

function identity(t: T, lang: Lang, p: PublicProfile): HTMLElement {
  const box = el('div', 'pf-id')
  let avatar: HTMLElement
  if (p.avatarUrl) {
    // свой аватар — круг: ПК кладёт его уже обрезанным в круг с прозрачными углами, квадрат смотрелся бы плиткой
    avatar = el('div', 'pf-avatar pf-avatar--photo')
    avatar.append(el('span', 'pf-cover__ph', p.displayName[0]?.toUpperCase() ?? ''), image(p.avatarUrl, 'pf-cover__img'))
  } else {
    // нет аватара — человека показывают его обложки, а не буква в кружке
    avatar = collageOf(profileCovers(p), p.displayName, 'pf-avatar')
  }
  const text = el('div', 'pf-id__text')
  const line = [`@${p.username}`]
  if (p.number) line.push(`#${p.number}`)
  const since = sinceText(t, lang, p)
  if (since) line.push(since)
  const name = el('h1', 'pf-name', p.displayName)
  // имя в одну строку по ширине шапки: кегль подбирается по длине (profile.css), а не режется многоточием
  name.style.setProperty('--len', String(nameLength(p.displayName)))
  styleNick(name, p.look)
  const handle = el('p', 'pf-handle', line.join(' · '))
  if (p.deep) {
    const deep = el('span', 'pf-deep', 'Sonar Deep')
    deep.title = t.t('Подписка Sonar Deep')
    handle.append(deep)
  }
  text.append(name, handle)
  aboutOf(t, p.look, text)
  // «Добавить в друзья»: друзья живут в приложении (входа на сайте нет) — ссылка открывает этот профиль в Sonar,
  // там кнопка знает, друзья ли вы уже (SITE_PROFILE §3). Ссылку `sonar://` понимает только Sonar на iPhone; на компьютере
  // кнопки нет — инструкция «где найти в приложении» на чужой странице читалась как мусор (Э5)
  const ios = /iPhone|iPad|iPod/.test(navigator.userAgent) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1)
  if (ios) {
    const add = el('a', 'pf-add', t.t('Добавить в друзья'))
    add.href = `sonar://user/${encodeURIComponent(p.username)}`
    add.title = t.t('Откроется Sonar на этом профиле')
    text.append(add)
  }
  box.append(avatar, text)
  return box
}

/** Ник как в приложении (ПК `Nick.svelte`): цвет и эффект; второй цвет — только у переливающегося.
 *  Шрифт ника сайт не грузит — остаётся свой. */
function styleNick(name: HTMLElement, look: ProfileLook | null): void {
  if (!look) return
  if (look.color) name.style.setProperty('--nick-1', look.color)
  if (look.color2) name.style.setProperty('--nick-2', look.color2)
  if (look.color) name.classList.add('pf-name--color')
  if (look.effect !== 'none') name.classList.add('pf-name--fx', `pf-name--fx-${look.effect}`)
}

const LINK_LABEL: Record<ProfileLink['kind'], string> = { telegram: 'Telegram', discord: 'Discord', site: 'Сайт' }

/** Статус, «о себе» и ссылки хозяина — текстом; ссылки — без передачи страницы и без веса для поисковиков. */
function aboutOf(t: T, look: ProfileLook | null, into: HTMLElement): void {
  if (!look) return
  if (look.status) into.append(el('p', 'pf-status', look.status))
  if (look.bio) into.append(el('p', 'pf-bio', look.bio))
  if (!look.links.length) return
  const links = el('div', 'pf-links')
  for (const l of look.links) {
    const a = el('a', 'pf-link', l.kind === 'site' ? t.t(LINK_LABEL.site) : LINK_LABEL[l.kind])
    a.href = l.url
    a.target = '_blank'
    a.rel = 'noopener noreferrer nofollow ugc'
    a.title = l.url
    links.append(a)
  }
  into.append(links)
}

/** Друзья — до 8 аватаров, ссылки на их профили (SITE_PROFILE §3). */
function friendsSection(t: T, lang: Lang, f: NonNullable<PublicProfile['friends']>): HTMLElement {
  const sec = section(withCount(t.t('Друзья'), f.count, lang))
  const row = el('div', 'pf-friends')
  f.users.forEach((u, j) => {
    const a = el('a', 'pf-friend')
    a.href = href(lang, `/@${u.username}`)
    a.title = u.displayName
    a.style.setProperty('--j', String(j))
    if (u.avatarUrl) a.append(image(u.avatarUrl, 'pf-friend__img'))
    else a.append(el('span', 'pf-friend__ph', u.displayName[0]?.toUpperCase() ?? ''))
    a.append(el('span', 'pf-friend__name', u.displayName))
    row.append(a)
  })
  sec.append(row)
  return sec
}

function eq(): HTMLElement {
  const box = el('span', 'pf-eq')
  box.setAttribute('aria-hidden', 'true')
  for (let i = 0; i < EQ_BARS; i++) box.append(el('span', 'pf-eq__bar'))
  return box
}

/** «Сейчас слушает»: полоска и время досчитываются на странице от снимка сервера. Возвращает ещё и остановку таймера. */
function live(t: T, track: LiveTrack, serverNow: number, page: string): { node: HTMLElement; stop: () => void } {
  const card = linkOrBox('pf-live', trackHref(track, page), t.t('Открыть страницу трека'))
  const info = el('div', 'pf-live__info')
  const label = el('p', 'pf-live__label')
  label.append(eq(), document.createTextNode(t.t('Сейчас слушает')))
  info.append(label, el('p', 'pf-live__title', track.title))
  if (track.artist) info.append(el('p', 'pf-live__artist', track.artist))
  card.append(cover(track.coverUrl, track.title, 'pf-cover pf-cover--live'), info)
  if (!track.durationMs) return { node: card, stop: () => {} }

  const duration = track.durationMs
  const bar = el('div', 'pf-live__bar')
  const fill = el('span', 'pf-live__fill')
  const at = el('span', 'pf-live__time')
  bar.append(fill)
  const times = el('div', 'pf-live__times')
  times.append(at, el('span', 'pf-live__time', formatDuration(duration)))
  info.append(bar, times)
  const opened = performance.now()
  const paint = () => {
    const pos = livePosition(track, serverNow, performance.now() - opened)
    fill.style.transform = `scaleX(${pos / duration})`
    at.textContent = formatDuration(pos)
    if (pos >= duration) clearInterval(timer)
  }
  const timer = setInterval(paint, TICK_MS)
  paint()
  return { node: card, stop: () => clearInterval(timer) }
}

function last(t: T, lang: Lang, lp: LastPlayed, serverNow: number, page: string): HTMLElement {
  const card = linkOrBox('pf-live pf-live--last', trackHref(lp.track, page), t.t('Открыть страницу трека'))
  const info = el('div', 'pf-live__info')
  const ago = agoParts(serverNow - lp.at)
  const when = ago ? new Intl.RelativeTimeFormat(lang, { numeric: 'auto' }).format(-ago.n, ago.unit) : ''
  info.append(el('p', 'pf-live__label', when ? `${t.t('Последнее')} · ${when}` : t.t('Последнее')), el('p', 'pf-live__title', lp.track.title))
  if (lp.track.artist) info.append(el('p', 'pf-live__artist', lp.track.artist))
  card.append(cover(lp.track.coverUrl, lp.track.title, 'pf-cover pf-cover--live'), info)
  return card
}

// ——— разделы ———

/** «Как слушает»: четыре равные цифры (без одной гигантской — она давила страницу) и ритм за 30 дней рядом.
 *  Нули не пишем: серия в один день — не серия. */
function listening(t: T, lang: Lang, nf: Intl.NumberFormat, s: ProfileStats | null, days: readonly number[] | null, serverNow: number): HTMLElement {
  const sec = section(t.t('Как слушает'))
  const body = el('div', 'pf-listen')
  if (s) {
    const listen = listenParts(s.totalMs)
    const tiles: [number, string][] = [
      [
        s.totalMs > 0 ? listen.n : 0,
        listen.unit === 'h'
          ? t.tn(listen.n, 'час музыки|часа музыки|часов музыки')
          : t.tn(listen.n, 'минута музыки|минуты музыки|минут музыки'),
      ],
      [s.plays, t.tn(s.plays, 'прослушивание|прослушивания|прослушиваний')],
      [s.artists, t.tn(s.artists, 'исполнитель|исполнителя|исполнителей')],
      [s.streakDays >= STREAK_MIN ? s.streakDays : 0, t.tn(s.streakDays, 'день подряд|дня подряд|дней подряд')],
    ]
    const dl = el('dl', 'pf-stats')
    tiles.forEach(([n, label], j) => {
      if (n <= 0) return
      const tile = el('div', 'pf-stat')
      tile.style.setProperty('--j', String(j))
      // в разметке подпись первой (dt → dd), на экране число сверху — порядком в стилях
      tile.append(el('dt', 'pf-stat__label', label), el('dd', 'pf-stat__n', nf.format(n)))
      dl.append(tile)
    })
    if (dl.childElementCount) body.append(dl)
  }
  if (days) body.append(rhythm(t, lang, days, serverNow))
  sec.append(body)
  return sec
}

/** Ритм — полоса из 30 столбиков (минуты за день), сегодня справа и цветом акцента. Подписи дат — во всплывашке.
 *  Сервер режет дни по UTC и по своим часам, поэтому и даты считаем от `now` сервера в UTC — иначе подпись съезжала бы
 *  на день у посетителя в другом поясе. */
function rhythm(t: T, lang: Lang, days: readonly number[], serverNow: number): HTMLElement {
  const box = el('figure', 'pf-rhythm')
  const sum = rhythmSummary(days)
  const bars = el('div', 'pf-rhythm__bars')
  bars.setAttribute('role', 'img')
  const label = t.tn(sum.active, '{n} день из 30 с музыкой|{n} дня из 30 с музыкой|{n} дней из 30 с музыкой')
  bars.setAttribute('aria-label', label)
  const fmt = new Intl.DateTimeFormat(lang, { day: 'numeric', month: 'short', timeZone: 'UTC' })
  const today = serverNow || Date.now()
  days.forEach((m, j) => {
    const bar = el('span', `pf-rhythm__bar${j === days.length - 1 ? ' is-today' : ''}${m === 0 ? ' is-empty' : ''}`)
    // пустой день — ноль (останется полоска 2 px), иначе он был бы ростом с «одну минуту»
    bar.style.setProperty('--h', String(m > 0 && sum.max ? Math.max(0.06, m / sum.max) : 0))
    bar.style.setProperty('--j', String(j))
    bar.title = `${fmt.format(new Date(today - (days.length - 1 - j) * 86_400_000))} · ${t.t('{n} мин', { n: m })}`
    bars.append(bar)
  })
  const axis = el('div', 'pf-rhythm__axis')
  axis.append(el('span', '', t.t('30 дней назад')), el('span', '', t.t('сегодня')))
  const cap = el('figcaption', 'pf-rhythm__cap')
  cap.append(el('span', 'pf-rhythm__active', label))
  if (sum.avgMin) cap.append(el('span', 'pf-rhythm__avg', t.t('в среднем {n} мин в такой день', { n: sum.avgMin })))
  box.append(cap, bars, axis)
  return box
}

/** Топ недели — номер, обложка, название; справа сколько раз. Строка ведёт на страницу трека. */
function topWeek(t: T, tracks: readonly RankedTrack[], page: string): HTMLElement {
  const sec = section(t.t('Топ недели'))
  const ol = el('ol', 'pf-top')
  tracks.forEach((track, i) => {
    const li = el('li', 'pf-top__item')
    li.style.setProperty('--j', String(i))
    const row = linkOrBox('pf-top__row', trackHref(track, page), t.t('Открыть страницу трека'))
    const text = el('div', 'pf-track__text')
    text.append(el('span', 'pf-track__title', track.title))
    if (track.artist) text.append(el('span', 'pf-track__artist', track.artist))
    row.append(el('span', 'pf-top__n', String(i + 1)), cover(track.coverUrl, track.title, 'pf-cover pf-cover--top'), text)
    if (track.plays) row.append(el('span', 'pf-top__plays', t.tn(track.plays, '{n} раз|{n} раза|{n} раз')))
    li.append(row)
    ol.append(li)
  })
  sec.append(ol)
  return sec
}

/** Исполнители — ровные плитки обложек (первая больше не раздувает ряд); под именем — сколько раз и доля от всей
 *  музыки, полоска — относительно первого. */
function topArtists(t: T, artists: readonly TopArtist[], totalPlays: number): HTMLElement {
  const sec = section(t.t('Чаще всего слушает'))
  const ol = el('ol', 'pf-artists')
  // колонок не меньше пяти: два исполнителя не раздуваются на всю ширину, пять-шесть заполняют ряд без дыры справа
  ol.style.setProperty('--n', String(Math.max(artists.length, 5)))
  const shares = artistShares(artists, totalPlays)
  const max = Math.max(1, ...artists.map((a) => a.plays))
  artists.forEach((a, i) => {
    const li = el('li', 'pf-artist')
    li.style.setProperty('--j', String(i))
    li.style.setProperty('--share', String(a.plays / max))
    li.append(cover(a.coverUrl, a.name, 'pf-cover pf-cover--sq'), el('span', 'pf-artist__name', a.name))
    if (a.plays) {
      const times = t.tn(a.plays, '{n} раз|{n} раза|{n} раз')
      const share = shares?.[i] ?? 0
      li.append(el('span', 'pf-artist__plays', share > 0 ? `${times} · ${share} %` : times))
    }
    li.append(el('span', 'pf-artist__bar'))
    ol.append(li)
  })
  sec.append(ol)
  return sec
}

function trackRow(t: T, track: PublicTrack, i: number, page: string): HTMLElement {
  const li = el('li', 'pf-track')
  li.style.setProperty('--j', String(i))
  const row = linkOrBox('pf-track__row', trackHref(track, page), t.t('Открыть страницу трека'))
  const text = el('div', 'pf-track__text')
  text.append(el('span', 'pf-track__title', track.title))
  if (track.artist) text.append(el('span', 'pf-track__artist', track.artist))
  row.append(cover(track.coverUrl, track.title), text)
  if (track.durationMs) row.append(el('span', 'pf-track__time', formatDuration(track.durationMs)))
  li.append(row)
  return li
}

function likes(t: T, likes: NonNullable<PublicProfile['likes']>, page: string): HTMLElement {
  const sec = section(t.t('Любимые'), t.tn(likes.count, '{n} трек|{n} трека|{n} треков'))
  if (likes.tracks.length) {
    const ul = el('ul', 'pf-tracks')
    likes.tracks.forEach((track, i) => ul.append(trackRow(t, track, i, page)))
    sec.append(ul)
  }
  return sec
}

function playlists(t: T, lang: Lang, lists: readonly PublicPlaylist[], total: number): HTMLElement {
  const sec = section(withCount(t.t('Плейлисты'), total, lang))
  const grid = el('ul', 'pf-cards')
  lists.forEach((p, i) => {
    const li = el('li', 'pf-card')
    li.style.setProperty('--j', String(i))
    const meta = [t.tn(p.trackCount, '{n} трек|{n} трека|{n} треков')]
    if (p.durationMs) meta.push(formatDuration(p.durationMs))
    li.append(
      collageOf(p.covers, '', 'pf-cover pf-cover--sq'),
      el('span', 'pf-card__title', p.name || t.t('Плейлист')),
      el('span', 'pf-card__meta', meta.join(' · ')),
    )
    grid.append(li)
  })
  sec.append(grid)
  return sec
}

function showcase(t: T, items: readonly ShowcaseItem[]): HTMLElement {
  const sec = section(t.t('Витрина'))
  const grid = el('ul', 'pf-cards pf-cards--show')
  items.forEach((s, i) => {
    const li = el('li', 'pf-card')
    li.style.setProperty('--j', String(i))
    li.append(cover(s.coverUrl, s.title, 'pf-cover pf-cover--sq'), el('span', 'pf-card__title', s.title))
    if (s.subtitle) li.append(el('span', 'pf-card__meta', s.subtitle))
    grid.append(li)
  })
  sec.append(grid)
  return sec
}

let stopLive: () => void = () => {}

/** Фон шапки — обложка того, что играет (нет — первая узнаваемая обложка профиля или аватар). Тот же адрес — не трогаем. */
function setBackdrop(hero: HTMLElement, p: PublicProfile): void {
  // свой фон или баннер хозяина важнее обложек: это его шапка, как в приложении
  const back = p.look?.backgroundUrl ?? p.look?.bannerUrl ?? profileCovers(p, 1)[0] ?? p.avatarUrl
  let bg = hero.querySelector<HTMLElement>('.pf-hero__bg')
  if (!back) {
    bg?.remove()
    hero.closest<HTMLElement>('.pf')?.style.removeProperty('--pf-accent')
    return
  }
  if (bg?.dataset.src === back) return
  if (!bg) {
    bg = el('div', 'pf-hero__bg')
    bg.setAttribute('aria-hidden', 'true')
    hero.prepend(bg)
  }
  bg.dataset.src = back
  bg.replaceChildren(image(back, 'pf-hero__img'))
  tintFrom(hero, back)
}

/** Цвет акцента профиля из той же обложки (полоска, эквалайзер, доли исполнителей). Картинку CDN без CORS прочитать
 *  нельзя — тогда акцент — цвет сайта. Отдельный запрос в режиме CORS (обычно из кэша браузера), чтобы фон не зависел от CORS. */
function tintFrom(hero: HTMLElement, url: string): void {
  const probe = new Image()
  probe.crossOrigin = 'anonymous'
  probe.referrerPolicy = 'no-referrer'
  probe.decoding = 'async'
  const host = () => hero.closest<HTMLElement>('.pf')
  probe.addEventListener(
    'load',
    () => {
      // шапку к этому времени уже вставили в `.pf` (renderProfile собирает её до вставки); обложка сменилась — не наша
      const target = host()
      if (!target || hero.querySelector<HTMLElement>('.pf-hero__bg')?.dataset.src !== url) return
      try {
        const c = document.createElement('canvas')
        c.width = c.height = 32
        const ctx = c.getContext('2d', { willReadFrequently: true })
        if (!ctx) return
        ctx.drawImage(probe, 0, 0, 32, 32)
        const color = pickAccent(ctx.getImageData(0, 0, 32, 32).data)
        if (color) target.style.setProperty('--pf-accent', accentCss(color))
        else target.style.removeProperty('--pf-accent')
      } catch {
        target.style.removeProperty('--pf-accent') // холст «испачкан» чужой картинкой — без акцента
      }
    },
    { once: true },
  )
  probe.addEventListener('error', () => host()?.style.removeProperty('--pf-accent'), { once: true })
  probe.src = url
}

/** Карточка трека в шапке: «Сейчас слушает» с полоской или «Последнее»; прежняя снимается вместе с таймером. */
function setLive(hero: HTMLElement, lang: Lang, p: PublicProfile): void {
  stopLive()
  stopLive = () => {}
  const t = useT(lang)
  const page = href(lang, '/t/')
  let card: HTMLElement | null = null
  if (p.nowPlaying) {
    const made = live(t, p.nowPlaying, p.now, page)
    stopLive = made.stop
    card = made.node
  } else if (p.lastPlayed && p.now) {
    card = last(t, lang, p.lastPlayed, p.now, page)
  }
  const old = hero.querySelector('.pf-live')
  if (card && old) old.replaceWith(card)
  else if (card) hero.append(card)
  else old?.remove()
  // вторая колонка — только под карточку трека: без неё имя занимает всю ширину
  hero.classList.toggle('pf-hero--live', card !== null)
}

/** Страница уже открыта, а трек сменился: меняются только карточка трека и фон шапки — остальное не мигает,
 *  фокус и прокрутка на месте. Цифры и списки обновятся при следующем открытии страницы. */
export function updateLive(host: HTMLElement, lang: Lang, p: PublicProfile): void {
  const hero = host.querySelector<HTMLElement>('.pf-hero')
  if (!hero) return
  setBackdrop(hero, p)
  setLive(hero, lang, p)
}

/** Собрать профиль в `host` (старое содержимое заменяется, таймер прежней полоски останавливается). */
export function renderProfile(host: HTMLElement, lang: Lang, p: PublicProfile): void {
  const t = useT(lang)
  const nf = new Intl.NumberFormat(lang)
  const page = href(lang, '/t/')

  const hero = el('header', 'pf-hero')
  setBackdrop(hero, p)
  hero.append(identity(t, lang, p))
  setLive(hero, lang, p)

  const blocks: HTMLElement[] = []
  if (p.stats || p.rhythm) blocks.push(listening(t, lang, nf, p.stats, p.rhythm, p.now))
  // топ недели и Любимые — оба списки треков: на широком экране рядом («сейчас» и «навсегда»), а не два ряда во всю ширину
  const week = p.topTracks.length ? topWeek(t, p.topTracks, page) : null
  const loved = p.likes ? likes(t, p.likes, page) : null
  if (week && loved) {
    const pair = el('div', 'pf-pair')
    pair.append(week, loved)
    blocks.push(pair)
  } else if (week) blocks.push(week)
  if (p.topArtists.length) blocks.push(topArtists(t, p.topArtists, p.stats?.plays ?? 0))
  if (p.showcase.length) blocks.push(showcase(t, p.showcase))
  if (p.playlists) blocks.push(playlists(t, lang, p.playlists, p.playlistCount))
  if (loved && !week) blocks.push(loved)
  if (p.friends?.users.length) blocks.push(friendsSection(t, lang, p.friends))
  if (!hasContent(p)) {
    // скрытые разделы не перечисляем; «закрыт» — только когда скрыто всё, иначе человек просто ещё ничего не слушал
    const closed = SECTIONS.every((s) => p.private.includes(s))
    blocks.push(
      el(
        'p',
        'pf-sec pf-note',
        closed ? t.t('Профиль закрыт настройками приватности.') : t.t('Тут пока тихо: прослушиваний, лайков и плейлистов ещё нет.'),
      ),
    )
  }
  blocks.forEach((b, i) => b.style.setProperty('--i', String(i + 1)))
  host.replaceChildren(hero, ...blocks)
  host.hidden = false
}
