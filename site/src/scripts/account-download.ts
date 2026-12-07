// Живая часть вкладки «Скачать» кабинета (docs/WEB_ACCOUNT.md Э7): версии — `GET /api/builds/site` (без входа, разбор
// общий с главной: `lib/builds-live.ts`), устройства человека — `GET /api/web/devices`. Какие строки и в каком порядке —
// `lib/account-download.ts` (покрыта тестами). Данные сервера в разметку — только textContent, адрес — только через
// `isSafeUrl`. Устройства не ответили — не беда: наверху остаётся платформа браузера; не ответили версии — «недоступно».
import { apiErrorKind } from '../lib/account'
import { readDevices, type SecurityDevice } from '../lib/account-security'
import {
  availablePlatforms,
  browserPlatform,
  buildsFor,
  platformReason,
  splitPlatforms,
  splitVersions,
  type BuildChannel,
} from '../lib/account-download'
import { buildNumber, dateLabel, isSafeUrl, optionLabel, parseSiteBuilds, sizeLabel, type SiteBuild, type SiteBuilds } from '../lib/builds-live'
import type { Platform } from '../lib/releases'
import type { Lang } from '../i18n'

interface DownloadStrings {
  lang: Lang
  names: Record<Platform, string>
  version: string
  versionBuild: string
  unit: string
  currentWord: string
  download: string
  downloadLabel: string
  older: string
  hereNow: string
  signedInHere: string
  mineTitle: string
  otherTitle: string
  allTitle: string
  ios: { steps: string[]; faqLead: string; faqLink: string; faqHref: string }
}

export interface DownloadView {
  load: () => Promise<void>
  reset: () => void
}

const BUILDS_TIMEOUT_MS = 5000

function show(el: HTMLElement | null, on: boolean): void {
  if (el) el.hidden = !on
}

/** Версии для сайта; не ответили или ответ не того формата — `null`. */
async function fetchBuilds(): Promise<SiteBuilds | null> {
  try {
    const res = await fetch('/api/builds/site', {
      credentials: 'omit',
      signal: AbortSignal.timeout(BUILDS_TIMEOUT_MS),
      headers: { Accept: 'application/json' },
    })
    return res.ok ? parseSiteBuilds(await res.json().catch(() => null)) : null
  } catch (err) {
    console.warn('account: список версий не загрузился', err)
    return null
  }
}

type DevicesReply = SecurityDevice[] | 'lost'

/** Сессии аккаунта. Не ответили — пусто (платформа браузера всё равно покажется); конец сессии — `'lost'`. */
async function fetchDevices(): Promise<DevicesReply> {
  try {
    const res = await fetch('/api/web/devices', { cache: 'no-store', credentials: 'same-origin', headers: { Accept: 'application/json' } })
    const data: unknown = await res.json().catch(() => null)
    if (!res.ok) return apiErrorKind(res.status, data) === 'unauthorized' ? 'lost' : []
    return readDevices(data) ?? []
  } catch (err) {
    console.warn('account: устройства для «Скачать» не загрузились', err)
    return []
  }
}

export function initDownload(root: HTMLElement, onSessionLost: () => void, channel: BuildChannel = 'release'): DownloadView {
  const raw = root.querySelector('[data-dl-strings]')?.textContent
  if (!raw) return { load: async () => {}, reset: () => {} }
  const s = JSON.parse(raw) as DownloadStrings
  const q = <T extends HTMLElement>(selector: string): T | null => root.querySelector<T>(selector)

  const loading = q('[data-dl-loading]')
  const empty = q('[data-dl-empty]')
  const body = q('[data-dl-body]')
  const mineBox = q('[data-dl-mine]')
  const mineList = q('[data-dl-mine-list]')
  const otherBox = q('[data-dl-other]')
  const otherList = q('[data-dl-other-list]')
  const otherTitle = q('[data-dl-other-title]')

  const icons = new Map<string, HTMLElement>()
  root.querySelectorAll<HTMLElement>('[data-dl-icons] [data-platform]').forEach((el) => icons.set(el.dataset.platform ?? '', el))

  let run = 0

  const showState = (state: 'loading' | 'empty' | 'body') => {
    show(loading, state === 'loading')
    show(empty, state === 'empty')
    show(body, state === 'body')
  }

  const text = (tag: 'p' | 'span', className: string, value: string): HTMLElement => {
    const el = document.createElement(tag)
    el.className = className
    el.textContent = value
    return el
  }

  function metaLine(platform: Platform, b: SiteBuild): string {
    const build = platform === 'ios' ? buildNumber(b.tag) : ''
    const version = (build ? s.versionBuild : s.version).replace('{v}', b.version).replace('{b}', build)
    return [version, dateLabel(b.publishedAt, s.lang), sizeLabel(b.size, s.unit)].filter(Boolean).join(' · ')
  }

  function olderVersions(older: readonly SiteBuild[]): HTMLElement | null {
    const safe = older.filter((b) => isSafeUrl(b.url))
    if (safe.length === 0) return null
    const summary = document.createElement('summary')
    summary.textContent = s.older
    const list = document.createElement('ul')
    list.className = 'older__list'
    for (const b of safe) {
      const link = document.createElement('a')
      link.className = 'link'
      link.href = b.url
      link.textContent = [optionLabel(b, s.lang, s.currentWord), sizeLabel(b.size, s.unit)].filter(Boolean).join(' · ')
      const li = document.createElement('li')
      li.append(link)
      list.append(li)
    }
    const details = document.createElement('details')
    details.className = 'older'
    details.append(summary, list)
    return details
  }

  function iosHelp(): HTMLElement {
    const steps = document.createElement('ol')
    steps.className = 'steps'
    for (const step of s.ios.steps) {
      const li = document.createElement('li')
      li.textContent = step
      steps.append(li)
    }
    const link = document.createElement('a')
    link.className = 'link'
    link.href = s.ios.faqHref
    link.textContent = s.ios.faqLink
    const faq = document.createElement('p')
    faq.className = 'steps__faq'
    faq.append(`${s.ios.faqLead} `, link)
    const box = document.createElement('div')
    box.className = 'ios-help'
    box.append(steps, faq)
    return box
  }

  function reasonLine(platform: Platform, sessions: readonly SecurityDevice[], browser: Platform | null): string {
    const reason = platformReason(platform, sessions, browser)
    if (!reason) return ''
    return reason.kind === 'here' ? s.hereNow : s.signedInHere.replace('{name}', reason.name)
  }

  /** Строка платформы; `null` — у неё нет годной ссылки на текущую сборку. */
  function row(platform: Platform, builds: SiteBuilds, why: string): HTMLLIElement | null {
    const { current, older } = splitVersions(buildsFor(builds, platform, channel))
    if (!current || !isSafeUrl(current.url)) return null

    const icon = document.createElement('span')
    icon.className = 'plat__icon'
    const source = icons.get(platform)
    if (source) icon.append(...[...source.childNodes].map((n) => n.cloneNode(true)))

    const name = s.names[platform]
    const meta = metaLine(platform, current)
    const info = document.createElement('div')
    info.className = 'plat__text'
    info.append(text('p', 'plat__name', name), text('p', 'plat__meta', meta))
    if (why) info.append(text('p', 'plat__why', why))

    const button = document.createElement('a')
    button.className = 'btn btn--primary plat__btn'
    button.href = current.url
    button.setAttribute('download', '')
    button.setAttribute('aria-label', s.downloadLabel.replace('{name}', name).replace('{version}', current.version))
    button.textContent = s.download

    const li = document.createElement('li')
    li.className = 'plat'
    li.dataset.platform = platform
    li.append(icon, info, button)

    const extras = [olderVersions(older), platform === 'ios' ? iosHelp() : null].filter((el): el is HTMLElement => el !== null)
    if (extras.length > 0) {
      const more = document.createElement('div')
      more.className = 'plat__more'
      more.append(...extras)
      li.append(more)
    }
    return li
  }

  function render(builds: SiteBuilds, sessions: readonly SecurityDevice[]): boolean {
    const browser = browserPlatform(navigator.userAgent, navigator.maxTouchPoints)
    const { mine, other } = splitPlatforms(sessions, browser, availablePlatforms(builds, channel))
    const rows = (platforms: readonly Platform[], withWhy: boolean) =>
      platforms.flatMap((p) => row(p, builds, withWhy ? reasonLine(p, sessions, browser) : '') ?? [])
    const mineRows = rows(mine, true)
    const otherRows = rows(other, false)
    if (mineRows.length + otherRows.length === 0) return false

    mineList?.replaceChildren(...mineRows)
    otherList?.replaceChildren(...otherRows)
    if (otherTitle) otherTitle.textContent = mineRows.length > 0 ? s.otherTitle : s.allTitle
    show(mineBox, mineRows.length > 0)
    show(otherBox, otherRows.length > 0)
    return true
  }

  async function load(): Promise<void> {
    const me = ++run
    showState('loading')
    const [builds, devices] = await Promise.all([fetchBuilds(), fetchDevices()])
    if (me !== run) return
    if (devices === 'lost') return onSessionLost()
    showState(builds && render(builds, devices) ? 'body' : 'empty')
  }

  /** Сессии нет: из памяти уходит всё, что относилось к прошлому человеку (названия устройств). */
  function reset(): void {
    run++
    mineList?.replaceChildren()
    otherList?.replaceChildren()
    showState('loading')
  }

  return { load, reset }
}
