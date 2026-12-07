// Живая часть вкладки «Покупки» кабинета (docs/WEB_ACCOUNT.md Э5): `GET /api/web/purchases` страницами по 20, кнопка
// «Показать ещё» ведёт курсором `next_before`. Логика разбора и подписи — `lib/account-purchases.ts` (покрыта тестами).
// Данные человека в разметку — только через textContent.
import { apiErrorKind } from '../lib/account'
import {
  PAGE_SIZE,
  amountLabel,
  mergePurchases,
  purchaseDate,
  purchaseTitle,
  purchasesQuery,
  readPurchasePage,
  type Purchase,
  type PurchaseMethod,
  type PurchaseNote,
  type TermLabels,
} from '../lib/account-purchases'
import type { Lang } from '../i18n'

interface PurchaseStrings {
  lang: Lang
  terms: TermLabels
  methods: Record<PurchaseMethod, string>
  notes: Record<PurchaseNote, string>
  more: string
  moreLoading: string
  retry: string
  moreFailed: string
}

export interface PurchasesView {
  load: () => Promise<void>
  reset: () => void
}

interface Reply {
  readonly ok: boolean
  readonly status: number
  readonly data: unknown
}

async function getJson(url: string): Promise<Reply> {
  const res = await fetch(url, { cache: 'no-store', credentials: 'same-origin', headers: { Accept: 'application/json' } })
  return { ok: res.ok, status: res.status, data: await res.json().catch(() => null) }
}

function show(el: HTMLElement | null, on: boolean): void {
  if (el) el.hidden = !on
}

export function initPurchases(root: HTMLElement, onSessionLost: () => void): PurchasesView {
  const raw = root.querySelector('[data-pur-strings]')?.textContent
  if (!raw) return { load: async () => {}, reset: () => {} }
  const s = JSON.parse(raw) as PurchaseStrings
  const q = <T extends HTMLElement>(selector: string): T | null => root.querySelector<T>(selector)

  const loading = q('[data-pur-loading]')
  const failed = q('[data-pur-failed]')
  const body = q('[data-pur-body]')
  const empty = q('[data-pur-empty]')
  const list = q('[data-pur-list]')
  const more = q('[data-pur-more]')
  const moreError = q('[data-pur-more-error]')
  const moreBtn = q<HTMLButtonElement>('[data-pur-more-btn]')

  let shown: Purchase[] = []
  let nextBefore: string | null = null
  let moreFailedOnce = false
  /** Номер загрузки: ответ устаревшего запроса (выход, повторная загрузка) ничего не рисует. */
  let run = 0

  const showState = (state: 'loading' | 'failed' | 'body') => {
    show(loading, state === 'loading')
    show(failed, state === 'failed')
    show(body, state === 'body')
  }

  function row(p: Purchase): HTMLLIElement {
    const title = document.createElement('span')
    title.className = 'purchase__title'
    title.textContent = purchaseTitle(p, s.terms)

    const meta = document.createElement('p')
    meta.className = 'purchase__meta'
    const parts = [purchaseDate(p, s.lang), s.methods[p.method]]
    for (const text of parts) {
      const span = document.createElement('span')
      span.textContent = text
      meta.append(span)
    }
    if (p.note) {
      const pill = document.createElement('span')
      pill.className = 'pill'
      pill.textContent = s.notes[p.note]
      meta.append(pill)
    }

    const text = document.createElement('span')
    text.className = 'purchase__text'
    text.append(title, meta)

    const amount = document.createElement('span')
    amount.className = 'purchase__amount'
    amount.textContent = amountLabel(p)

    const li = document.createElement('li')
    li.className = 'purchase'
    li.append(text, amount)
    return li
  }

  function render(): void {
    list?.replaceChildren(...shown.map(row))
    show(list, shown.length > 0)
    show(empty, shown.length === 0)
    show(more, nextBefore !== null)
    if (moreBtn) {
      moreBtn.disabled = false
      moreBtn.textContent = moreFailedOnce ? s.retry : s.more
    }
    if (moreError) {
      moreError.textContent = moreFailedOnce ? s.moreFailed : ''
      show(moreError, moreFailedOnce)
    }
  }

  /** Страница покупок; `null` — не получилось (нет связи или сервер ответил не тем). Конец сессии — `'lost'`. */
  async function fetchPage(before: string | null): Promise<ReturnType<typeof readPurchasePage> | 'lost'> {
    const res = await getJson(`/api/web/purchases${purchasesQuery(before, PAGE_SIZE)}`)
    if (!res.ok && apiErrorKind(res.status, res.data) === 'unauthorized') return 'lost'
    return res.ok ? readPurchasePage(res.data) : null
  }

  async function load(): Promise<void> {
    const me = ++run
    showState('loading')
    try {
      const page = await fetchPage(null)
      if (me !== run) return
      if (page === 'lost') return onSessionLost()
      if (!page) throw new Error('purchases: неверный ответ')
      shown = mergePurchases([], page.items)
      nextBefore = page.nextBefore
      moreFailedOnce = false
      render()
      showState('body')
    } catch (err) {
      if (me !== run) return
      console.warn('account: покупки не загрузились', err)
      showState('failed')
    }
  }

  async function loadMore(): Promise<void> {
    if (nextBefore === null || !moreBtn || moreBtn.disabled) return
    const me = run
    moreBtn.disabled = true
    moreBtn.textContent = s.moreLoading
    show(moreError, false)
    try {
      const page = await fetchPage(nextBefore)
      if (me !== run) return
      if (page === 'lost') return onSessionLost()
      if (!page) throw new Error('purchases: неверный ответ')
      shown = mergePurchases(shown, page.items)
      // курсор не сдвинулся — страницы кончились, иначе «Показать ещё» крутилось бы вечно
      nextBefore = page.items.length > 0 ? page.nextBefore : null
      moreFailedOnce = false
    } catch (err) {
      if (me !== run) return
      console.warn('account: следующая страница покупок не загрузилась', err)
      moreFailedOnce = true
    }
    render()
  }

  q('[data-pur-retry]')?.addEventListener('click', () => void load())
  moreBtn?.addEventListener('click', () => void loadMore())

  /** Сессии нет: из памяти уходит всё, что относилось к прошлому человеку. */
  function reset(): void {
    run++
    shown = []
    nextBefore = null
    moreFailedOnce = false
    list?.replaceChildren()
    showState('loading')
  }

  return { load, reset }
}
