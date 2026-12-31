// Страница «Скачать»: выбор версии. Сервер молчит или версия у платформы одна — ничего не меняется, кнопки ведут на
// текущую сборку, как в разметке. Тексты из сервера идут только через textContent, адрес — только проверенный.
import { API_URL } from '../config'
import {
  type SiteBuild,
  type SiteBuilds,
  isSafeUrl,
  optionLabel,
  parseSiteBuilds,
  releaseOnly,
  sizeLabel,
} from '../lib/builds-live'
import { versionText } from '../lib/build-version'
import type { Platform } from '../lib/releases'

const TIMEOUT_MS = 5000
const PLATFORMS: readonly Platform[] = ['windows', 'ios', 'android']

async function fetchBuilds(): Promise<SiteBuilds | null> {
  if (!API_URL) return null
  const res = await fetch(`${API_URL}/builds/site`, {
    credentials: 'omit',
    signal: AbortSignal.timeout(TIMEOUT_MS),
    headers: { Accept: 'application/json' },
  })
  if (!res.ok) throw new Error(`builds ${res.status}`)
  // на главной — только выпуск: текущая сборка CI (dev) не должна выглядеть «текущей версией» для вошедшего разработчика
  const builds = parseSiteBuilds(await res.json())
  return builds ? releaseOnly(builds) : null
}

function initPicker(panel: HTMLElement, list: readonly SiteBuild[], lang: string): void {
  const pick = panel.querySelector<HTMLElement>('[data-pick]')
  const select = pick?.querySelector<HTMLSelectElement>('[data-pick-select]')
  const button = panel.querySelector<HTMLAnchorElement>('[data-dl-btn]')
  if (!pick || !select || !button || list.length < 2) return

  // версия и размер — над кнопкой, один раз на блок; у выбора их не повторяем
  const versionEl = panel.querySelector<HTMLElement>('[data-win-version], [data-ios-version], [data-android-version]')
  const sizeEl = panel.querySelector<HTMLElement>('[data-win-size], [data-ios-size], [data-android-size]')
  const currentWord = pick.dataset.currentWord ?? ''

  select.replaceChildren(
    ...list.map((b, i) => {
      const option = document.createElement('option')
      option.value = String(i)
      option.textContent = optionLabel(b, lang, currentWord)
      return option
    }),
  )
  const start = Math.max(0, list.findIndex((b) => b.current))
  select.value = String(start)

  const show = (b: SiteBuild): void => {
    if (versionEl) {
      versionEl.textContent = versionText(b.version, versionEl.dataset.template)
      versionEl.closest<HTMLElement>('[data-meta]')?.removeAttribute('hidden')
    }
    if (sizeEl) {
      const size = sizeLabel(b.size, sizeEl.dataset.unit ?? '')
      sizeEl.textContent = size ? ` · ${size}` : ''
    }
  }
  show(list[start])

  select.addEventListener('change', () => {
    const b = list[Number(select.value)]
    if (!b || !isSafeUrl(b.url)) return
    button.href = b.url
    show(b)
  })

  pick.hidden = false
}

export async function initBuildsLive(boxes: readonly HTMLElement[]): Promise<void> {
  if (!boxes.length) return
  let builds: SiteBuilds | null
  try {
    builds = await fetchBuilds()
  } catch (err) {
    console.warn('builds: /api/builds/site недоступен, кнопки ведут на текущую версию', err)
    return
  }
  if (!builds) return
  const lang = document.documentElement.lang || 'ru'
  if (builds.macos?.[0]) {
    for (const title of document.querySelectorAll<HTMLElement>('[data-mac-title]')) {
      if (title.dataset.macTitle) title.textContent = title.dataset.macTitle
      if (title.dataset.macPageTitle) document.title = title.dataset.macPageTitle
    }
    for (const action of document.querySelectorAll<HTMLAnchorElement>('[data-mac-browser="true"]')) {
      const label = action.querySelector('[data-download-label]')
      if (label && action.dataset.macosLabel) label.textContent = action.dataset.macosLabel
    }
  }
  for (const box of boxes) {
    const macPanel = box.querySelector<HTMLElement>('[data-panel="macos"]')
    const mac = builds.macos?.[0]
    if (macPanel && mac) {
      const button = macPanel.querySelector<HTMLAnchorElement>('[data-mac-btn]')
      const state = macPanel.querySelector<HTMLElement>('[data-mac-state]')
      const version = macPanel.querySelector<HTMLElement>('[data-mac-version]')
      const size = macPanel.querySelector<HTMLElement>('[data-mac-size]')
      if (button && state && version && size) {
        button.href = mac.url
        button.hidden = false
        state.hidden = true
        version.textContent = versionText(mac.version, version.dataset.template)
        version.closest<HTMLElement>('[data-meta]')?.removeAttribute('hidden')
        const label = sizeLabel(mac.size, size.dataset.unit ?? '')
        size.textContent = label ? ` · ${label}` : ''
      }
    }
    for (const platform of PLATFORMS) {
      const panel = box.querySelector<HTMLElement>(`[data-panel="${platform}"]`)
      if (panel) initPicker(panel, builds[platform], lang)
    }
  }
}
