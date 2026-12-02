// Юр-страницы: продавец и контакты с сервера (`/api/config` → `legal`). Сервер молчит — остаётся текст по умолчанию,
// он уже в разметке. Подстановки идут только через textContent и собранные ссылки — никакого innerHTML.
import {
  type LegalLive,
  type LiveKind,
  type LiveLine,
  type LiveStrings,
  editionDate,
  liveLines,
  liveParts,
  readLegal,
} from '../lib/legal-live'

const TIMEOUT_MS = 5000

function paragraph(line: LiveLine): HTMLParagraphElement {
  const p = document.createElement('p')
  for (const part of liveParts(line)) {
    if ('text' in part) {
      p.append(part.text)
      continue
    }
    const a = document.createElement('a')
    a.className = 'link'
    a.href = part.link.href
    a.textContent = part.link.text
    if (part.link.href.startsWith('https://')) {
      a.target = '_blank'
      a.rel = 'noopener'
    }
    p.append(a)
  }
  return p
}

/** Юр-данные правились в админке позже текста — в шапке их дата. */
function updateDate(root: HTMLElement, legal: LegalLive, template: string): void {
  const el = root.querySelector<HTMLElement>('[data-legal-date]')
  const day = el ? editionDate(el.dataset.legalDate ?? '', legal) : null
  if (!el || !day) return
  const date = new Intl.DateTimeFormat(el.dataset.lang, { day: 'numeric', month: 'long', year: 'numeric' }).format(
    new Date(`${day}T12:00:00Z`),
  )
  el.textContent = template.replace('{date}', date)
  el.classList.add('is-live')
}

async function fetchConfig(): Promise<unknown> {
  const res = await fetch('/api/config', {
    credentials: 'omit',
    signal: AbortSignal.timeout(TIMEOUT_MS),
    headers: { Accept: 'application/json' },
  })
  if (!res.ok) throw new Error(`config ${res.status}`)
  return res.json()
}

export async function initLegalLive(root: HTMLElement): Promise<void> {
  const blocks = [...root.querySelectorAll<HTMLElement>('[data-legal-live]')]
  const stringsEl = root.querySelector('[data-legal-strings]')
  if (!blocks.length || !stringsEl?.textContent) return
  const strings = JSON.parse(stringsEl.textContent) as LiveStrings
  let config: unknown
  try {
    config = await fetchConfig()
  } catch (err) {
    console.warn('legal: /api/config недоступен, остаётся текст по умолчанию', err)
    return
  }
  const legal = readLegal(config)
  if (!legal) return
  for (const block of blocks) {
    const lines = liveLines(block.dataset.legalLive as LiveKind, legal, strings)
    if (!lines) continue
    block.replaceChildren(...lines.map(paragraph))
    block.classList.add('is-live')
  }
  updateDate(root, legal, strings.date)
}
