// Блок «Приглашения» во вкладке «Профиль» (WEB_ACCOUNT Э12): ссылка из `GET /api/web/referral`, «Скопировать»,
// «Поделиться», QR (рисуется здесь, из ссылки, без сторонних сервисов) и три цифры. Разбор ответа, путь QR и логика
// «Поделиться» — `lib/account-profile.ts` (покрыто тестами). Данные сервера кладём только через textContent / атрибуты.
import { encode } from 'uqr'
import { apiErrorKind } from '../lib/account'
import { qrPath, readReferral, rublesLabel, shareLink, type Referral } from '../lib/account-profile'
import type { Lang } from '../i18n'

interface InviteStrings {
  lang: Lang
  copy: string
  copied: string
  copyFailed: string
  shared: string
  shareTitle: string
  qrLabel: string
}

export interface ReferralView {
  load: () => Promise<void>
  reset: () => void
}

const SVG_NS = 'http://www.w3.org/2000/svg'
const FLASH_MS = 1800

/** QR как `<svg>`: один путь, цвет модулей — `currentColor` плашки. */
function qrSvg(link: string): SVGSVGElement {
  const { size, d } = qrPath(encode(link, { ecc: 'M', border: 0 }).data)
  const svg = document.createElementNS(SVG_NS, 'svg')
  svg.setAttribute('viewBox', `0 0 ${size} ${size}`)
  svg.setAttribute('shape-rendering', 'crispEdges')
  svg.setAttribute('aria-hidden', 'true')
  const path = document.createElementNS(SVG_NS, 'path')
  path.setAttribute('d', d)
  path.setAttribute('fill', 'currentColor')
  svg.append(path)
  return svg
}

export function initReferral(root: HTMLElement, onSessionLost: () => void): ReferralView {
  const q = <T extends HTMLElement>(selector: string): T | null => root.querySelector<T>(selector)
  const s = JSON.parse(q('[data-invite-strings]')?.textContent ?? 'null') as InviteStrings | null
  const loading = q('[data-invite-loading]')
  const failed = q('[data-invite-failed]')
  const body = q('[data-invite-body]')
  const qr = q('[data-invite-qr]')
  const url = q('[data-invite-url]')
  const copyBtn = q<HTMLButtonElement>('[data-invite-copy]')
  const shareBtn = q<HTMLButtonElement>('[data-invite-share]')
  const error = q('[data-invite-error]')
  if (!s) return { load: async () => {}, reset: () => {} }

  let referral: Referral | null = null
  let run = 0
  let flashTimer = 0

  const show = (state: 'loading' | 'failed' | 'body') => {
    if (loading) loading.hidden = state !== 'loading'
    if (failed) failed.hidden = state !== 'failed'
    if (body) body.hidden = state !== 'body'
  }
  const text = (selector: string, value: string) => {
    const el = q(selector)
    if (el) el.textContent = value
  }
  const setError = (message: string) => {
    if (!error) return
    error.textContent = message
    error.hidden = !message
  }
  /** Подпись кнопки на секунду меняется («Скопировано») и возвращается. */
  const flash = (btn: HTMLButtonElement | null, label: string, back: string) => {
    if (!btn) return
    btn.textContent = label
    window.clearTimeout(flashTimer)
    flashTimer = window.setTimeout(() => (btn.textContent = back), FLASH_MS)
  }

  function render(r: Referral): void {
    text('[data-invite-url]', r.link)
    text('[data-invite-invited]', String(r.invited))
    text('[data-invite-paid]', String(r.paid))
    text('[data-invite-balance]', rublesLabel(r.balance, s!.lang))
    if (qr) {
      qr.replaceChildren(qrSvg(r.link))
      qr.setAttribute('aria-label', s!.qrLabel)
    }
    setError('')
    if (copyBtn) copyBtn.textContent = s!.copy
    show('body')
  }

  async function load(): Promise<void> {
    const me = ++run
    show('loading')
    try {
      const res = await fetch('/api/web/referral', {
        credentials: 'same-origin',
        cache: 'no-store',
        headers: { Accept: 'application/json' },
      })
      const data: unknown = await res.json().catch(() => null)
      if (me !== run) return
      if (!res.ok && apiErrorKind(res.status, data) === 'unauthorized') return onSessionLost()
      const next = res.ok ? readReferral(data) : null
      if (!next) throw new Error(`referral: ${res.status}`)
      referral = next
      render(next)
    } catch (err) {
      if (me !== run) return
      console.warn('account: приглашения не загрузились', err)
      referral = null
      show('failed')
    }
  }

  const copy = (value: string) => navigator.clipboard.writeText(value)

  copyBtn?.addEventListener('click', async () => {
    if (!referral) return
    try {
      await copy(referral.link)
    } catch (err) {
      console.warn('account: буфер обмена недоступен', err)
      setError(s.copyFailed)
      return
    }
    setError('')
    flash(copyBtn, s.copied, s.copy)
  })

  shareBtn?.addEventListener('click', async () => {
    if (!referral) return
    const share = typeof navigator.share === 'function' ? (d: { title?: string; url: string }) => navigator.share(d) : undefined
    const result = await shareLink(referral.link, s.shareTitle, { share, copy })
    if (result === 'failed') setError(s.copyFailed)
    else setError('')
    if (result === 'copied') flash(copyBtn, s.copied, s.copy)
    if (result === 'shared') flash(shareBtn, s.shared, shareBtn.dataset.label ?? '')
  })
  if (shareBtn) shareBtn.dataset.label = shareBtn.textContent ?? ''

  q('[data-invite-retry]')?.addEventListener('click', () => void load())

  function reset(): void {
    run++
    referral = null
    qr?.replaceChildren()
    if (url) url.textContent = ''
    text('[data-invite-invited]', '')
    text('[data-invite-paid]', '')
    text('[data-invite-balance]', '')
    setError('')
    show('loading')
  }

  return { load, reset }
}
