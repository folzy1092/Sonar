// Страница «Скачать»: выбор версии. Сервер молчит или версия у платформы одна — ничего не меняется, кнопки ведут на
// текущую сборку, как в разметке. Тексты из сервера идут только через textContent, адрес — только проверенный.
import { API_URL } from '../config'
import {
  type SiteBuild,
  type SiteBuilds,
  buildNumber,
  isSafeUrl,
  optionLabel,
  parseSiteBuilds,
  pickNotes,
  sizeLabel,
} from '../lib/builds-live'
import type { Platform } from '../lib/releases'

const TIMEOUT_MS = 5000
const PLATFORMS: readonly Platform[] = ['windows', 'ios']

async function fetchBuilds(): Promise<SiteBuilds | null> {
  if (!API_URL) return null
  const res = await fetch(`${API_URL}/builds/site`, {
    credentials: 'omit',
    signal: AbortSignal.timeout(TIMEOUT_MS),
    headers: { Accept: 'application/json' },
  })
  if (!res.ok) throw new Error(`builds ${res.status}`)
  return parseSiteBuilds(await res.json())
}

function initPicker(panel: HTMLElement, list: readonly SiteBuild[], lang: string): void {
  const pick = panel.querySelector<HTMLElement>('[data-pick]')
  const select = pick?.querySelector<HTMLSelectElement>('[data-pick-select]')
  const button = panel.querySelector<HTMLAnchorElement>('[data-dl-btn]')
  const newsEl = pick?.querySelector<HTMLElement>('[data-pick-news]')
  const notesEl = pick?.querySelector<HTMLElement>('[data-pick-notes]')
  if (!pick || !select || !button || !newsEl || !notesEl || list.length < 2) return

  // версия и размер — над кнопкой, один раз на блок; у выбора их не повторяем
  const versionEl = panel.querySelector<HTMLElement>('[data-win-version], [data-ios-version]')
  const sizeEl = panel.querySelector<HTMLElement>('[data-win-size], [data-ios-size]')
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
      const build = buildNumber(b.tag)
      const { template = '{v}', templateShort = template } = versionEl.dataset
      const text = build ? template : templateShort
      versionEl.textContent = text.replace('{v}', b.version).replace('{b}', build)
    }
    if (sizeEl) {
      const size = sizeLabel(b.size, sizeEl.dataset.unit ?? '')
      sizeEl.textContent = size ? ` · ${size}` : ''
    }
    const notes = pickNotes(b.notes, lang)
    notesEl.textContent = notes
    notesEl.lang = b.notes[lang] ? lang : b.notes.en ? 'en' : 'ru'
    newsEl.hidden = !notes
  }
  show(list[start])

  select.addEventListener('change', () => {
    const b = list[Number(select.value)]
    if (!b || !isSafeUrl(b.url)) return
    button.href = b.url
    show(b)
  })

  // пока выбор открыт, «Что нового» выбранной версии — под кнопкой; общий блок из сборки сайта не нужен
  panel.querySelectorAll<HTMLElement>('[data-static-news]').forEach((el) => {
    el.hidden = true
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
  for (const box of boxes) {
    for (const platform of PLATFORMS) {
      const panel = box.querySelector<HTMLElement>(`[data-panel="${platform}"]`)
      if (panel) initPicker(panel, builds[platform], lang)
    }
  }
}
