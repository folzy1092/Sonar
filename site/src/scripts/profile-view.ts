// Публичный профиль `/@username` (docs/SITE_PROFILE.md §2, COMMUNITY Э5): страница слушателя, главное в ней — музыка.
// Шапка на всю ширину на размытой обложке того, что играет: аватар (или коллаж обложек), имя, `@ник · №`, значок Deep;
// справа — «Сейчас слушает» с бегущей полоской. Ниже — «Как слушает»: четыре цифры и ритм за 30 дней, топ недели
// с номерами, исполнители ровными плитками с долей, витрина, плейлисты, Любимые, друзья. Пустой или скрытый раздел
// не рисуется вовсе; «Скачать» и слоган — в подвале сайта, на чужом профиле их не повторяем.
// Всё из сервера кладётся через textContent и https-картинки (`safeImage` в lib/profile.ts), разметку из данных не собираем.
// Что показано — то и нажимается: трек ведёт на свою страницу сайта (`/t/#…`, там «Слушать» и «Открыть в Sonar»),
// исполнитель, альбом — на страницу сервиса (без ref — поиск), плейлист раскрывается списком треков прямо в профиле,
// Любимые подгружаются страницами, столбик ритма подписывает день. Без ссылки остаётся только трек, у которого нет
// ни сервиса, ни id (локальный файл): вести его некуда.
import { API_URL } from '../config'
import { accentCss, pickAccent } from '../lib/cover-accent'
import { href, useT, type Lang } from '../i18n'
import { NICK_SHORT, nickFitScale } from '../lib/nick-fit'
import {
  agoParts,
  artistShares,
  artistTarget,
  formatDuration,
  hasContent,
  listenParts,
  livePosition,
  profileCovers,
  readLikesPage,
  readPlaylistTracks,
  rhythmSummary,
  SECTIONS,
  showcaseTarget,
  trackHref,
  type LastPlayed,
  type LiveTrack,
  type NickEffect,
  type ProfileStats,
  type PublicPlaylist,
  type ProfileLink,
  type ProfileLook,
  type PublicProfile,
  type PublicTrack,
  type RankedTrack,
  type ShowcaseItem,
  type Target,
  type TopArtist,
} from '../lib/profile'

type T = ReturnType<typeof useT>
const STREAK_MIN = 2
const EQ_BARS = 4
const COLLAGE = 4
const TICK_MS = 1000
const FETCH_TIMEOUT_MS = 8_000
const LIKES_PAGE = 50
/** Сколько строк плейлиста рисуем сразу; остальное — «Показать ещё» без запроса (в плейлисте их до 1000). */
const LIST_CHUNK = 50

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

/** Всё, что нужно разделам для запросов и ссылок: ник хозяина, язык и страница трека нужного языка. */
interface Ctx {
  readonly t: T
  readonly lang: Lang
  readonly username: string
  readonly page: string
}

/** GET к публичному API без входа; сеть, таймаут, не JSON — `null` (раздел покажет «не получилось», страница не ломается). */
async function getJson(path: string): Promise<{ status: number; body: unknown } | null> {
  if (!API_URL) return null
  try {
    const res = await fetch(`${API_URL}${path}`, { signal: AbortSignal.timeout(FETCH_TIMEOUT_MS), headers: { Accept: 'application/json' } })
    return { status: res.status, body: res.status === 200 ? await res.json() : null }
  } catch {
    return null
  }
}

/** Ссылка по цели: свои страницы — в этой же вкладке, сервис — в новой. Без цели — просто блок. */
function targetOrBox(cls: string, target: Target | null, t: T): HTMLElement {
  if (!target) return el('div', cls)
  const a = el('a', cls)
  a.href = target.url
  if (target.external) {
    a.target = '_blank'
    a.rel = 'noopener noreferrer'
    a.title = t.t('Открыть в сервисе')
  } else {
    a.title = t.t('Открыть страницу трека')
  }
  return a
}

function moreButton(label: string): HTMLButtonElement {
  const b = el('button', 'pf-more', label)
  b.type = 'button'
  return b
}

let panelSeq = 0

/** Раскрывающийся плейлист: одна панель на раздел под сеткой карточек, внутри — треки открытого плейлиста
 *  (`GET /public/users/{ник}/playlists/{id}` — те же правила приватности, что у списка в профиле). Строка трека —
 *  ссылка на его страницу. Повторное нажатие или «Закрыть» сворачивает и возвращает фокус на карточку. */
function playlistPanel(ctx: Ctx): { node: HTMLElement; open: (trigger: HTMLButtonElement, id: string, name: string) => void } {
  const { t } = ctx
  const node = el('div', 'pf-plist')
  node.id = `pf-plist-${++panelSeq}`
  node.tabIndex = -1
  node.hidden = true
  let current: HTMLButtonElement | null = null
  let ticket = 0

  const close = (refocus: boolean) => {
    ticket++
    node.hidden = true
    node.replaceChildren()
    current?.setAttribute('aria-expanded', 'false')
    if (refocus) current?.focus()
    current = null
  }

  const head = (name: string, meta?: string): HTMLElement => {
    const box = el('div', 'pf-plist__head')
    const text = el('div', 'pf-plist__text')
    text.append(el('h3', 'pf-plist__title', name))
    if (meta) text.append(el('span', 'pf-plist__meta', meta))
    const x = el('button', 'pf-plist__close', t.t('Закрыть'))
    x.type = 'button'
    x.addEventListener('click', () => close(true))
    box.append(text, x)
    return box
  }

  const open = (trigger: HTMLButtonElement, id: string, name: string) => {
    if (current === trigger) return close(true)
    current?.setAttribute('aria-expanded', 'false')
    current = trigger
    trigger.setAttribute('aria-expanded', 'true')
    trigger.setAttribute('aria-controls', node.id)
    const mine = ++ticket
    node.hidden = false
    node.setAttribute('aria-busy', 'true')
    node.replaceChildren(head(name), el('p', 'pf-plist__note', t.t('Загружаем…')))
    node.focus({ preventScroll: true })
    node.scrollIntoView({ block: 'nearest', behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth' })
    void getJson(`/public/users/${encodeURIComponent(ctx.username)}/playlists/${encodeURIComponent(id)}`).then((res) => {
      if (mine !== ticket) return
      node.removeAttribute('aria-busy')
      const data = res ? readPlaylistTracks(res.status, res.body) : null
      if (!data) {
        node.replaceChildren(head(name), el('p', 'pf-plist__note', t.t('Не получилось открыть плейлист')))
        return
      }
      const meta = t.tn(data.tracks.length, '{n} трек|{n} трека|{n} треков')
      const body: HTMLElement[] = [head(data.name || name, meta)]
      if (!data.tracks.length) {
        body.push(el('p', 'pf-plist__note', t.t('В плейлисте пока нет треков')))
      } else {
        const ul = el('ul', 'pf-tracks')
        let shown = 0
        const more = moreButton(t.t('Показать ещё'))
        const draw = () => {
          data.tracks.slice(shown, shown + LIST_CHUNK).forEach((track, i) => ul.append(trackRow(t, track, i, ctx.page)))
          shown = Math.min(data.tracks.length, shown + LIST_CHUNK)
          more.hidden = shown >= data.tracks.length
        }
        more.addEventListener('click', draw)
        draw()
        body.push(ul, more)
      }
      node.replaceChildren(...body)
    })
  }
  return { node, open }
}

// ——— шапка ———

function sinceText(t: T, lang: Lang, p: PublicProfile): string {
  if (!p.createdAt) return ''
  const date = new Intl.DateTimeFormat(lang, { dateStyle: 'long' }).format(new Date(p.createdAt))
  return t.t('В Sonar с {date}', { date }).replace(/^./, (c) => c.toLowerCase())
}

/** Эффекты, у которых есть поля сверх текста (свечение, тень, обводка): на них ник оставляет по полуэму с каждой стороны. */
const NICK_GLOW: ReadonlySet<NickEffect> = new Set(['neon', 'cartoon', '3d', 'retro'])

let stopFit: () => void = () => {}

/** Кегль имени замером, а не по «средней ширине буквы»: у широких начертаний и у ника со свечением средняя буква врёт, и
 *  ник рвался посреди слова. Имя рисуется в одну строку крупно (потолок — в CSS), здесь замеряется его ширина и берётся
 *  масштаб (`nickFitScale`, как на ПК); короткий ник не режется и не рвётся никогда, длинный, который и в минимальном
 *  кегле не влез, переносится по словам. Замер повторяется, когда меняется ширина шапки и когда догрузились шрифты. */
function fitName(name: HTMLElement, box: HTMLElement, effect: NickEffect): void {
  const glow = NICK_GLOW.has(effect)
  const length = [...(name.textContent ?? '')].length
  let done = false
  let seen = -1
  const fit = () => {
    if (done) return
    name.style.fontSize = ''
    name.classList.remove('pf-name--wrap')
    const size = parseFloat(getComputedStyle(name).fontSize)
    const room = box.clientWidth
    if (!(size > 0) || !(room > 0)) return
    name.style.width = 'max-content'
    const natural = name.getBoundingClientRect().width + (glow ? size : 0)
    name.style.width = ''
    let scale = nickFitScale(room, natural, length, size)
    const short = length <= NICK_SHORT
    // короткий ник не рвётся и не режется даже в самом тесном случае: если нижней границы масштаба мало, берём сколько нужно
    if (short && natural * scale > room) scale = Math.floor((room / natural) * 980) / 1000
    if (scale < 1) name.style.fontSize = `${Math.round(size * scale * 100) / 100}px`
    if (!short && natural * scale > room + 0.5) name.classList.add('pf-name--wrap')
  }
  const watch = new ResizeObserver(() => {
    // только ширина: подбор меняет высоту имени, и без этой проверки замер гонял бы сам себя
    if (box.clientWidth === seen) return
    seen = box.clientWidth
    fit()
  })
  watch.observe(box)
  void document.fonts?.ready.then(fit)
  stopFit = () => {
    done = true
    watch.disconnect()
  }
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
  styleNick(name, p.look)
  // имя в одну строку по ширине шапки: кегль подбирается замером после вставки в страницу (`fitName`)
  fitName(name, text, p.look?.effect ?? 'none')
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
  bars.setAttribute('role', 'group')
  const label = t.tn(sum.active, '{n} день из 30 с музыкой|{n} дня из 30 с музыкой|{n} дней из 30 с музыкой')
  bars.setAttribute('aria-label', label)
  const avg = sum.avgMin ? t.t('в среднем {n} мин в такой день', { n: sum.avgMin }) : ''
  const note = el('span', 'pf-rhythm__avg', avg)
  // подпись дня: наведением, фокусом с клавиатуры и нажатием (на телефоне нет наведения); уходит со столбика — снова «в среднем»
  const say = (text: string) => {
    note.textContent = text
    note.classList.toggle('is-day', text !== avg)
  }
  const fmt = new Intl.DateTimeFormat(lang, { day: 'numeric', month: 'short', timeZone: 'UTC' })
  const today = serverNow || Date.now()
  days.forEach((m, j) => {
    const bar = el('span', `pf-rhythm__bar${j === days.length - 1 ? ' is-today' : ''}${m === 0 ? ' is-empty' : ''}`)
    // пустой день — ноль (останется полоска 2 px), иначе он был бы ростом с «одну минуту»
    bar.style.setProperty('--h', String(m > 0 && sum.max ? Math.max(0.06, m / sum.max) : 0))
    bar.style.setProperty('--j', String(j))
    const text = `${fmt.format(new Date(today - (days.length - 1 - j) * 86_400_000))} · ${t.t('{n} мин', { n: m })}`
    bar.title = text
    bar.setAttribute('role', 'img')
    bar.setAttribute('aria-label', text)
    // в Tab — только дни с музыкой: тридцать остановок подряд было бы слишком, пустые читаются мышью и пальцем
    if (m > 0) bar.tabIndex = 0
    bar.addEventListener('pointerenter', () => say(text))
    bar.addEventListener('focus', () => say(text))
    bar.addEventListener('click', () => say(text))
    bar.addEventListener('pointerleave', (e) => {
      if (e.pointerType === 'mouse') say(avg)
    })
    bar.addEventListener('blur', () => say(avg))
    bars.append(bar)
  })
  const axis = el('div', 'pf-rhythm__axis')
  axis.append(el('span', '', t.t('30 дней назад')), el('span', '', t.t('сегодня')))
  const cap = el('figcaption', 'pf-rhythm__cap')
  cap.append(el('span', 'pf-rhythm__active', label), note)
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
  // плитка — ссылка на исполнителя в сервисе (по ref из открытых карточек, без него — поиск по имени)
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
    const link = targetOrBox('pf-artist__link', artistTarget(a), t)
    link.append(cover(a.coverUrl, a.name, 'pf-cover pf-cover--sq'), el('span', 'pf-artist__name', a.name))
    if (a.plays) {
      const times = t.tn(a.plays, '{n} раз|{n} раза|{n} раз')
      const share = shares?.[i] ?? 0
      link.append(el('span', 'pf-artist__plays', share > 0 ? `${times} · ${share} %` : times))
    }
    link.append(el('span', 'pf-artist__bar'))
    li.append(link)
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

/** Любимые: первые треки пришли с профилем, остальные — по кнопке страницами (`GET /public/users/{ник}/likes`),
 *  пока сервер не скажет, что дальше нет. */
function likes(ctx: Ctx, likes: NonNullable<PublicProfile['likes']>): HTMLElement {
  const { t } = ctx
  const sec = section(t.t('Любимые'), t.tn(likes.count, '{n} трек|{n} трека|{n} треков'))
  if (!likes.tracks.length) return sec
  const ul = el('ul', 'pf-tracks')
  likes.tracks.forEach((track, i) => ul.append(trackRow(t, track, i, ctx.page)))
  sec.append(ul)
  if (likes.tracks.length >= likes.count) return sec
  const more = moreButton(t.t('Показать ещё'))
  let after = likes.tracks.length
  let busy = false
  more.addEventListener('click', async () => {
    if (busy) return
    busy = true
    more.disabled = true
    const res = await getJson(`/public/users/${encodeURIComponent(ctx.username)}/likes?after=${after}&limit=${LIKES_PAGE}`)
    const data = res ? readLikesPage(res.status, res.body) : null
    busy = false
    more.disabled = false
    if (!data) {
      more.textContent = t.t('Не загрузилось, нажми ещё раз')
      return
    }
    const start = ul.childElementCount
    data.tracks.forEach((track, i) => ul.append(trackRow(t, track, i, ctx.page)))
    after = data.next ?? after + data.tracks.length
    more.textContent = t.t('Показать ещё')
    if (data.next === null || !data.tracks.length) more.remove()
    else (ul.children[start] as HTMLElement | undefined)?.querySelector<HTMLElement>('a')?.focus({ preventScroll: true })
  })
  sec.append(more)
  return sec
}

/** Карточка плейлиста: нажатие раскрывает его треки под сеткой (`playlistPanel`). */
function playlistCard(ctx: Ctx, panel: ReturnType<typeof playlistPanel>, i: number, id: string, name: string, covers: HTMLElement, meta: string): HTMLElement {
  const li = el('li', 'pf-card')
  li.style.setProperty('--j', String(i))
  const btn = el('button', 'pf-card__link')
  btn.type = 'button'
  btn.title = ctx.t.t('Открыть плейлист')
  btn.setAttribute('aria-expanded', 'false')
  btn.append(covers, el('span', 'pf-card__title', name))
  if (meta) btn.append(el('span', 'pf-card__meta', meta))
  btn.addEventListener('click', () => panel.open(btn, id, name))
  li.append(btn)
  return li
}

function playlists(ctx: Ctx, lists: readonly PublicPlaylist[], total: number): HTMLElement {
  const { t } = ctx
  const sec = section(withCount(t.t('Плейлисты'), total, ctx.lang))
  const grid = el('ul', 'pf-cards')
  const panel = playlistPanel(ctx)
  lists.forEach((p, i) => {
    const meta = [t.tn(p.trackCount, '{n} трек|{n} трека|{n} треков')]
    if (p.durationMs) meta.push(formatDuration(p.durationMs))
    const name = p.name || t.t('Плейлист')
    grid.append(playlistCard(ctx, panel, i, p.id, name, collageOf(p.covers, '', 'pf-cover pf-cover--sq'), meta.join(' · ')))
  })
  sec.append(grid, panel.node)
  return sec
}

/** Витрина: трек — на свою страницу сайта, альбом и исполнитель — в сервис, плейлист раскрывается как в «Плейлистах». */
function showcase(ctx: Ctx, items: readonly ShowcaseItem[]): HTMLElement {
  const { t } = ctx
  const sec = section(t.t('Витрина'))
  const grid = el('ul', 'pf-cards pf-cards--show')
  const panel = playlistPanel(ctx)
  items.forEach((s, i) => {
    // у плейлиста и альбома без обложки — нота, а не первая буква названия; буква — только у трека и исполнителя
    const art = cover(s.coverUrl, s.kind === 'playlist' || s.kind === 'album' ? '' : s.title, 'pf-cover pf-cover--sq')
    if (s.kind === 'playlist' && s.ref) {
      grid.append(playlistCard(ctx, panel, i, s.ref, s.title, art, s.subtitle))
      return
    }
    const li = el('li', 'pf-card')
    li.style.setProperty('--j', String(i))
    const link = targetOrBox('pf-card__link', showcaseTarget(s, ctx.page), t)
    link.append(art, el('span', 'pf-card__title', s.title))
    if (s.subtitle) link.append(el('span', 'pf-card__meta', s.subtitle))
    li.append(link)
    grid.append(li)
  })
  sec.append(grid, panel.node)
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
  const ctx: Ctx = { t, lang, username: p.username, page }

  stopFit() // замер прежнего имени (повторный показ профиля) снимается до того, как соберётся новое
  const hero = el('header', 'pf-hero')
  setBackdrop(hero, p)
  hero.append(identity(t, lang, p))
  setLive(hero, lang, p)

  const blocks: HTMLElement[] = []
  if (p.stats || p.rhythm) blocks.push(listening(t, lang, nf, p.stats, p.rhythm, p.now))
  // топ недели и Любимые — оба списки треков: на широком экране рядом («сейчас» и «навсегда»), а не два ряда во всю ширину
  const week = p.topTracks.length ? topWeek(t, p.topTracks, page) : null
  const loved = p.likes ? likes(ctx, p.likes) : null
  if (week && loved) {
    const pair = el('div', 'pf-pair')
    pair.append(week, loved)
    blocks.push(pair)
  } else if (week) blocks.push(week)
  if (p.topArtists.length) blocks.push(topArtists(t, p.topArtists, p.stats?.plays ?? 0))
  if (p.showcase.length) blocks.push(showcase(ctx, p.showcase))
  if (p.playlists) blocks.push(playlists(ctx, p.playlists, p.playlistCount))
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
