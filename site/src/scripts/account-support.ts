// Живая часть вкладки «Поддержка» кабинета (docs/WEB_ACCOUNT.md Э6, Э12): слева список обращений страницами с
// фильтрами и точкой «новый ответ», справа — пусто, форма нового обращения или переписка с ответом. Открытая переписка
// лежит в хэше (`#support/<id>`), чтобы перезагрузка вернула туда же, и обновляется раз в 20 секунд, пока вкладка видна.
// Разбор ответов, фильтры, «новый ответ», проверка формы и ошибки — `lib/account-support.ts`, подбор вопросов FAQ —
// `lib/faq-suggest.ts` (оба покрыты тестами). Данные сервера — только textContent.
import { parseTabHash } from '../lib/account'
import {
  MAX_FILES,
  PAGE_SIZE,
  SEEN_KEY,
  defaultPlatform,
  filterTickets,
  formProblem,
  hasNewReply,
  markSeen,
  mergeTickets,
  packSeenStore,
  parseSeenStore,
  parseSupportHash,
  readCreatedId,
  readTicketDetail,
  readTicketPage,
  supportErrorKind,
  supportHash,
  ticketBody,
  ticketsQuery,
  type FormProblem,
  type SeenMap,
  type Ticket,
  type TicketDetail,
  type TicketFilter,
  type TicketKind,
  type TicketPlatform,
  type TicketTopic,
} from '../lib/account-support'
import { suggestFaq } from '../lib/faq-suggest'
import { createUploader, type Uploader } from './account-support-upload'
import { messageItem, ticketHeader, ticketRow, type IconFactory, type SupportStrings } from './account-support-render'

// В памяти вкладки остаётся только текст активной формы. Без кода диагностики и вложений.
interface SupportDraft {
  view: ViewName
  filter: TicketFilter
  id: string | null
  kind: TicketKind | null
  topic: string
  platform: string
  text: string
  selection: [number, number]
  focused: boolean
  scroll: number
}

export interface SupportView {
  refresh: () => void
  snapshot: () => SupportDraft | null
  load: (draft?: SupportDraft | null) => Promise<void>
  reset: () => void
}

interface Reply {
  readonly ok: boolean
  readonly status: number
  readonly data: unknown
}

type ViewName = 'idle' | 'compose' | 'detail'

/** Как часто перечитываем открытое обращение, пока вкладка видна. */
const POLL_MS = 20_000
/** Подсказки FAQ появляются не на каждую букву. */
const FAQ_DELAY_MS = 200
const NARROW = '(max-width: 959.98px)'

async function call(path: string, init: { method?: string; body?: unknown } = {}): Promise<Reply> {
  const hasBody = init.body !== undefined
  const res = await fetch(`/api/web/support${path}`, {
    method: init.method ?? 'GET',
    cache: 'no-store',
    credentials: 'same-origin',
    headers: { Accept: 'application/json', ...(hasBody ? { 'Content-Type': 'application/json' } : {}) },
    body: hasBody ? JSON.stringify(init.body) : undefined,
  })
  return { ok: res.ok, status: res.status, data: await res.json().catch(() => null) }
}

const fill = (template: string, max: number): string => template.replace('{max}', String(max))

function setText(node: HTMLElement | null, text: string): void {
  if (!node) return
  node.textContent = text
  node.hidden = text === ''
}

/** Хранилище может быть закрыто (приватный режим, запрет): тогда «новый ответ» просто не запоминается. */
function writeSeenStore(store: { since: number; seen: SeenMap }): void {
  try {
    localStorage.setItem(SEEN_KEY, packSeenStore(store))
  } catch {
    // нет места или запрещено — не страшно
  }
}

/** Первое чтение ставит `since = сейчас` и сразу сохраняет его: старые ответы «новыми» не считаются. */
function readSeenStore(): { since: number; seen: SeenMap } {
  let raw: string | null = null
  try {
    raw = localStorage.getItem(SEEN_KEY)
  } catch {
    // хранилище закрыто: точка живёт только до перезагрузки
  }
  const store = parseSeenStore(raw, Date.now())
  if (store.fresh) writeSeenStore(store)
  return store
}

const toTicket = (d: TicketDetail): Ticket => ({
  id: d.id,
  kind: d.kind,
  topic: d.topic,
  platform: d.platform,
  status: d.status,
  createdAt: d.createdAt,
  updatedAt: d.updatedAt,
  lastMessageId: d.lastMessageId,
  preview: d.preview,
})

export function initSupport(root: HTMLElement, onSessionLost: () => void): SupportView {
  const raw = root.querySelector('[data-sup-strings]')?.textContent
  if (!raw) return { refresh: () => {}, load: async () => {}, reset: () => {}, snapshot: () => null }
  const s = JSON.parse(raw) as SupportStrings
  const q = <T extends HTMLElement>(selector: string): T | null => root.querySelector<T>(selector)
  const qa = <T extends HTMLElement>(selector: string): T[] => [...root.querySelectorAll<T>(selector)]

  const panel = q('[data-panel="support"]')
  const loading = q('[data-sup-loading]')
  const failed = q('[data-sup-failed]')
  const body = q('[data-sup-body]')
  const views = new Map<ViewName, HTMLElement>()
  qa('[data-sup-view]').forEach((v) => views.set(v.dataset.supView as ViewName, v))

  const filtersBox = q('.filters')
  const list = q('[data-sup-list]')
  const empty = q('[data-sup-empty]')
  const more = q('[data-sup-more]')
  const moreError = q('[data-sup-more-error]')
  const moreBtn = q<HTMLButtonElement>('[data-sup-more-btn]')
  const idleText = q('[data-sup-idle]')

  const form = q<HTMLFormElement>('[data-sup-form]')
  const fields = q('[data-sup-fields]')
  const textLabel = q('[data-sup-text-label]')
  const textError = q('[data-sup-text-error]')
  const codeError = q('[data-sup-code-error]')
  const formError = q('[data-sup-form-error]')
  const submit = q<HTMLButtonElement>('[data-sup-submit]')
  const faqBox = q('[data-sup-faq]')
  const faqList = q('[data-sup-faq-list]')

  const detailLoading = q('[data-sup-detail-loading]')
  const detailFailed = q('[data-sup-detail-failed]')
  const detailFailedText = q('[data-sup-detail-failed-text]')
  const ticketBox = q('[data-sup-ticket]')
  const ticketHead = q('[data-sup-ticket-head]')
  const scrollBox = q('[data-sup-scroll]')
  const msgs = q('[data-sup-msgs]')
  const olderButton = q<HTMLButtonElement>('[data-sup-older]')
  const olderError = q('[data-sup-older-error]')
  const closed = q('[data-sup-closed]')
  const reply = q<HTMLFormElement>('[data-sup-reply]')
  const replyTextError = q('[data-sup-reply-text-error]')
  const replyError = q('[data-sup-reply-error]')
  const replySubmit = q<HTMLButtonElement>('[data-sup-reply-submit]')

  let filter: TicketFilter = 'all'
  let tickets: Ticket[] = []
  let nextBefore: string | null = null
  let moreFailedOnce = false
  let ready = false
  let view: ViewName = 'idle'
  let openId: string | null = null
  let composeKind: TicketKind | null = null
  let seen: SeenMap = {}
  /** С какого момента ответы считаются новыми, если обращение ещё не открывали. */
  let since = 0
  /** Что показано в открытой переписке: чтобы прокручивать вниз только когда пришло новое. */
  let shown: TicketDetail | null = null
  let loadingOlder = false
  let replySending = false
  let selection = 0
  const seenObserver = typeof IntersectionObserver === 'undefined' ? null : new IntersectionObserver((entries) => {
    if (entries.some((e) => e.target === msgs?.lastElementChild && e.isIntersecting)) rememberShown()
  })

  function invalidateDetail(): void {
    selection++
    detailRun++
    seenObserver?.disconnect()
    shown = null
    loadingOlder = false
    replySending = false
    if (olderButton) olderButton.disabled = false
    setText(olderError, '')
  }
  let shownClosed = false
  /** Номера запросов: ответ устаревшего (выход, другое обращение) ничего не рисует. */
  let run = 0
  let detailRun = 0
  let sending = false
  let pending: 'compose' | 'reply' | null = null
  let pollTimer: ReturnType<typeof setInterval> | null = null
  let faqTimer: ReturnType<typeof setTimeout> | null = null

  // ---- значки вида ----

  const icons = new Map<TicketKind, Node>()
  qa<HTMLTemplateElement>('template[data-sup-icon]').forEach((tpl) => {
    const svg = tpl.content.firstElementChild
    if (svg) icons.set(tpl.dataset.supIcon as TicketKind, svg)
  })
  const icon: IconFactory = (kind) => icons.get(kind)?.cloneNode(true) ?? null

  // ---- вложения ----

  const template = q<HTMLTemplateElement>('[data-sup-attach]')

  /** Перетаскивание файлов на блок: кладём их во входной `<input type=file>` — дальше работает обычная загрузка. */
  function enableDrop(mount: HTMLElement): void {
    const zone = mount.querySelector<HTMLElement>('[data-up-drop]')
    const input = mount.querySelector<HTMLInputElement>('[data-up-input]')
    if (!zone || !input) return
    const hasFiles = (e: DragEvent) => [...(e.dataTransfer?.types ?? [])].includes('Files')
    const over = (e: DragEvent) => {
      if (!hasFiles(e)) return
      e.preventDefault()
      zone.classList.add('is-drag')
    }
    zone.addEventListener('dragenter', over)
    zone.addEventListener('dragover', over)
    zone.addEventListener('dragleave', (e) => {
      if (!e.relatedTarget || !zone.contains(e.relatedTarget as Node)) zone.classList.remove('is-drag')
    })
    zone.addEventListener('drop', (e) => {
      if (!hasFiles(e)) return
      e.preventDefault()
      zone.classList.remove('is-drag')
      const files = e.dataTransfer?.files
      if (!files || files.length === 0) return
      try {
        input.files = files
      } catch {
        return
      }
      input.dispatchEvent(new Event('change'))
    })
  }

  function mountUploader(name: 'compose' | 'reply', onChange: () => void): Uploader | null {
    const mount = q(`[data-sup-attach-mount="${name}"]`)
    if (!mount || !template) return null
    mount.append(template.content.cloneNode(true))
    enableDrop(mount)
    return createUploader(mount, s.upload, { lang: s.lang, onChange, onSessionLost })
  }
  const composeFiles = mountUploader('compose', () => onFilesChange('compose'))
  const replyFiles = mountUploader('reply', () => onFilesChange('reply'))

  // ---- виды и хэш ----

  function writeHash(id: string | null): void {
    if (parseTabHash(location.hash) !== 'support' && location.hash !== '') return
    const next = supportHash(id)
    if (location.hash !== next) history.replaceState(history.state, '', `${location.pathname}${location.search}${next}`)
  }

  /** Фокус только туда, где элемент виден: «Назад» на широком экране спрятан. */
  const focusVisible = (el: HTMLElement | null) => {
    if (el && el.offsetParent !== null) el.focus()
  }

  function syncPoll(): void {
    const want = view === 'detail' && openId !== null
    if (want && pollTimer === null) pollTimer = setInterval(poll, POLL_MS)
    if (!want && pollTimer !== null) {
      clearInterval(pollTimer)
      pollTimer = null
    }
  }

  function setView(name: ViewName, focus: HTMLElement | null = null, bringIntoView = false): void {
    view = name
    views.forEach((el, key) => (el.hidden = key !== name))
    body?.setAttribute('data-pane', name === 'idle' ? 'list' : 'main')
    syncPoll()
    if (bringIntoView && window.matchMedia(NARROW).matches) body?.scrollIntoView({ block: 'start' })
    focusVisible(focus)
  }

  function showState(state: 'loading' | 'failed' | 'body'): void {
    if (loading) loading.hidden = state !== 'loading'
    if (failed) failed.hidden = state !== 'failed'
    if (body) body.hidden = state !== 'body'
  }

  // ---- список ----

  function renderList(): void {
    const items = filterTickets(tickets, filter)
    const selected = view === 'detail' ? openId : null
    list?.replaceChildren(
      ...items.map((t) => ticketRow(t, s, { selected: t.id === selected, isNew: hasNewReply(t, seen, since), icon }, (id) => void openTicket(id))),
    )
    if (list) list.hidden = items.length === 0
    const none = tickets.length === 0
    if (empty) {
      setText(empty, items.length === 0 ? (none ? (nextBefore === null ? s.idle.none : '') : s.emptyFilter) : '')
      // «Обращений пока нет» на широком экране говорит правая часть, левая молчит
      empty.toggleAttribute('data-none', none)
    }
    if (filtersBox) filtersBox.hidden = none
    qa('[data-sup-filter]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.supFilter === filter)))
    setText(idleText, none ? s.idle.none : s.idle.some)
    if (more) more.hidden = nextBefore === null
    if (moreBtn) {
      moreBtn.disabled = false
      moreBtn.textContent = moreFailedOnce ? s.retry : s.more
    }
    setText(moreError, moreFailedOnce ? s.moreFailed : '')
  }

  /** Страница обращений; `null` — не получилось. Конец сессии — `'lost'`. */
  async function fetchPage(before: string | null) {
    const res = await call(`/tickets${ticketsQuery(before, PAGE_SIZE)}`)
    if (!res.ok && supportErrorKind(res.status, res.data) === 'unauthorized') return 'lost' as const
    return res.ok ? readTicketPage(res.data) : null
  }

  function snapshot(): SupportDraft | null {
    if (waiting) return waiting
    if (!ready) return null
    const compose = view === 'compose' && form
    const area = (compose || (view === 'detail' && reply) || null)?.querySelector('textarea')
    return {
      view, filter, id: openId, kind: composeKind,
      topic: compose ? field(compose, 'topic') : '',
      platform: compose ? field(compose, 'platform') : '',
      text: area?.value ?? '',
      selection: [area?.selectionStart ?? 0, area?.selectionEnd ?? 0],
      focused: document.activeElement === area,
      scroll: scrollBox?.scrollTop ?? 0,
    }
  }

  function restoreText(target: HTMLFormElement | null, draft: SupportDraft): void {
    const area = target?.querySelector('textarea')
    if (!area || area.value) return
    area.value = draft.text
    area.setSelectionRange(...draft.selection)
    if (draft.focused && !panel?.hidden && document.activeElement === document.body) area.focus({ preventScroll: true })
  }

  let waiting: SupportDraft | null = null
  async function load(draft: SupportDraft | null = waiting): Promise<void> {
    waiting = draft
    const me = ++run
    showState('loading')
    try {
      ;({ seen, since } = readSeenStore())
      const page = await fetchPage(null)
      if (me !== run) return
      if (page === 'lost') return onSessionLost()
      if (!page) throw new Error('support: неверный ответ')
      tickets = [...page.items]
      nextBefore = page.items.length > 0 ? page.nextBefore : null
      moreFailedOnce = false
      ready = true
      showState('body')
      if (draft) filter = draft.filter
      const id = draft?.id ?? parseSupportHash(location.hash)
      if (id) {
        await openTicket(id, false)
        return
      }
      waiting = null
      if (draft?.view === 'compose' && form) {
        setView('compose')
        for (const input of form.querySelectorAll<HTMLInputElement>('input[type="radio"]')) {
          if (input.name === 'platform') input.checked = input.value === draft.platform
          if (input.name === 'topic') input.checked = input.value === draft.topic
        }
        restoreText(form, draft)
        setKind(draft.kind, false)
        syncCompose()
      } else setView('idle')
      renderList()
    } catch (err) {
      if (me !== run) return
      console.warn('account: обращения не загрузились', err)
      showState('failed')
    }
  }

  /** Тихо перечитывает первую страницу: статусы и новые обращения. Уже подгруженные страницы остаются. */
  async function refreshList(): Promise<void> {
    const me = run
    try {
      const page = await fetchPage(null)
      if (me !== run || !ready) return
      if (page === 'lost') return onSessionLost()
      if (!page) return
      if (tickets.length === 0) nextBefore = page.items.length > 0 ? page.nextBefore : null
      tickets = mergeTickets(page.items, tickets)
      renderList()
    } catch (err) {
      console.warn('account: список обращений не обновился', err)
    }
  }

  async function loadMore(): Promise<void> {
    if (nextBefore === null || !moreBtn || moreBtn.disabled) return
    const me = run
    moreBtn.disabled = true
    moreBtn.textContent = s.moreLoading
    setText(moreError, '')
    try {
      const page = await fetchPage(nextBefore)
      if (me !== run) return
      if (page === 'lost') return onSessionLost()
      if (!page) throw new Error('support: неверный ответ')
      tickets = mergeTickets(tickets, page.items)
      // курсор не сдвинулся — страницы кончились, иначе «Показать ещё» крутилось бы вечно
      nextBefore = page.items.length > 0 ? page.nextBefore : null
      moreFailedOnce = false
    } catch (err) {
      if (me !== run) return
      console.warn('account: следующая страница обращений не загрузилась', err)
      moreFailedOnce = true
    }
    renderList()
  }

  /** «Назад» и «Отмена»: правая часть снова пустая (на телефоне — виден список). */
  function toIdle(): void {
    waiting = null
    openId = null
    invalidateDetail()
    writeHash(null)
    setView('idle')
    renderList()
    void refreshList()
  }

  // ---- форма нового обращения ----

  function setKind(kind: TicketKind | null, focus: boolean): void {
    composeKind = kind
    qa('[data-sup-kind]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.supKind === kind)))
    if (fields) fields.hidden = kind === null
    if (!kind) return
    setText(textLabel, s.textLabels[kind])
    qa('[data-sup-modes]').forEach((e) => (e.hidden = !(e.dataset.supModes ?? '').split(' ').includes(kind)))
    if (form && !form.querySelector('input[name="platform"]:checked')) {
      const radio = form.querySelector<HTMLInputElement>(`input[name="platform"][value="${defaultPlatform(navigator.userAgent, navigator.maxTouchPoints)}"]`)
      if (radio) radio.checked = true
    }
    updateFaq()
    if (focus) form?.querySelector('textarea')?.focus()
  }

  function openCompose(): void {
    waiting = null
    form?.reset()
    composeFiles?.clear()
    ;[textError, codeError, formError].forEach((e) => setText(e, ''))
    pending = null
    openId = null
    invalidateDetail()
    writeHash(null)
    setKind(null, false)
    setView('compose', q('[data-sup-kind]'), true)
    syncCompose()
    renderList()
  }

  const field = (f: HTMLFormElement, name: string): string => (f.elements.namedItem(name) as HTMLInputElement | RadioNodeList | null)?.value ?? ''

  /** До трёх вопросов из FAQ под текстом «Проблемы»; ссылки открываются в новой вкладке, чтобы не потерять написанное. */
  function updateFaq(): void {
    if (!faqBox || !faqList) return
    const hits = composeKind === 'support' && form ? suggestFaq(field(form, 'text'), s.faq.items) : []
    faqList.replaceChildren(
      ...hits.map((hit) => {
        const a = document.createElement('a')
        a.className = 'link'
        a.href = `${s.faq.base}#${encodeURIComponent(hit.id)}`
        a.target = '_blank'
        a.rel = 'noopener'
        a.textContent = hit.q
        const li = document.createElement('li')
        li.append(a)
        return li
      }),
    )
    faqBox.hidden = hits.length === 0
  }

  function syncCompose(): void {
    if (!submit) return
    const waiting = pending === 'compose' && composeFiles?.busy()
    submit.disabled = sending || !!waiting
    submit.textContent = sending ? s.sending : waiting ? s.waitingFiles : s.send
  }

  function syncReply(): void {
    if (!replySubmit) return
    const waiting = pending === 'reply' && replyFiles?.busy()
    replySubmit.disabled = replySending || !!waiting
    replySubmit.textContent = replySending ? s.sending : waiting ? s.waitingFiles : s.send
  }

  /** Файлы поменялись: если форма ждала загрузок и они кончились — отправляем. */
  function onFilesChange(which: 'compose' | 'reply'): void {
    if (which === 'compose') syncCompose()
    else syncReply()
    const files = which === 'compose' ? composeFiles : replyFiles
    if (pending === which && files && !files.busy()) {
      pending = null
      if (which === 'compose') void sendTicket()
      else void sendReply()
    }
  }

  /** Куда показать проблему формы. */
  function showProblem(problem: FormProblem, target: { text: HTMLElement | null; code: HTMLElement | null; form: HTMLElement | null }): void {
    const message = problem === 'too_long' ? fill(s.problems.too_long, s.maxText) : problem === 'too_many_files' ? fill(s.problems.too_many_files, MAX_FILES) : s.problems[problem]
    const place = problem === 'empty' || problem === 'too_long' ? target.text : problem === 'bad_code' ? target.code : target.form
    setText(place, message)
  }

  function startSend(which: 'compose' | 'reply'): void {
    const files = which === 'compose' ? composeFiles : replyFiles
    if (files?.busy()) {
      pending = which
      if (which === 'compose') syncCompose()
      else syncReply()
      return
    }
    if (which === 'compose') void sendTicket()
    else void sendReply()
  }

  async function sendTicket(): Promise<void> {
    if (!form || sending || composeKind === null) return
    ;[textError, codeError, formError].forEach((e) => setText(e, ''))
    const kind = composeKind
    const text = field(form, 'text')
    const logCode = kind === 'idea' ? '' : field(form, 'log_code')
    const problem = formProblem({ text, files: composeFiles?.count() ?? 0, filesFailed: composeFiles?.failed() ?? 0, logCode })
    if (problem) return showProblem(problem, { text: textError, code: codeError, form: formError })

    const me = run
    sending = true
    syncCompose()
    try {
      const res = await call('/tickets', {
        method: 'POST',
        body: ticketBody({
          kind,
          topic: (kind === 'support' ? field(form, 'topic') || null : null) as TicketTopic | null,
          platform: (field(form, 'platform') || null) as TicketPlatform | null,
          text,
          logCode,
          fileIds: composeFiles?.ids() ?? [],
        }),
      })
      if (me !== run) return
      const id = res.ok ? readCreatedId(res.data) : null
      if (res.ok && id) {
        form.reset()
        composeFiles?.clear()
        setKind(null, false)
        await openTicket(id)
        return
      }
      const errKind = supportErrorKind(res.status, res.data)
      if (errKind === 'unauthorized') return onSessionLost()
      if (errKind === 'log_code_unknown') setText(codeError, s.errors.log_code_unknown)
      else setText(formError, s.errors[errKind === 'blocked' || errKind === 'too_many' ? errKind : 'generic'])
    } catch (err) {
      if (me !== run) return
      console.warn('account: обращение не отправилось', err)
      setText(formError, s.errors.network)
    } finally {
      if (me === run) {
        sending = false
        syncCompose()
      }
    }
  }

  // ---- переписка ----

  function renderTicket(t: TicketDetail, prepend = false): void {
    const oldHeight = scrollBox?.scrollHeight ?? 0
    const oldTop = scrollBox?.scrollTop ?? 0
    const previousLast = shown?.messages.at(-1)
    const last = t.messages.at(-1)
    const atBottom = !scrollBox || oldHeight - oldTop - scrollBox.clientHeight < 24
    if (olderButton) olderButton.hidden = t.nextBefore === null
    ticketHead?.replaceChildren(...ticketHeader(t, s, icon))
    msgs?.replaceChildren(...t.messages.map((m) => messageItem(m, s)))
    const isClosed = t.status === 'closed'
    shownClosed = isClosed
    setText(closed, isClosed ? s.closedNote : '')
    if (reply) reply.hidden = isClosed
    if (scrollBox) {
      if (prepend) scrollBox.scrollTop = oldTop + scrollBox.scrollHeight - oldHeight
      else if (shown?.id !== t.id || (atBottom && (last?.id !== previousLast?.id || last?.createdAt !== previousLast?.createdAt))) {
        scrollBox.scrollTop = scrollBox.scrollHeight
      }
    }
    shown = t
    seenObserver?.disconnect()
    if (msgs?.lastElementChild) seenObserver?.observe(msgs.lastElementChild)
  }

  function detailState(state: 'loading' | 'failed' | 'ticket'): void {
    if (detailLoading) detailLoading.hidden = state !== 'loading'
    if (detailFailed) detailFailed.hidden = state !== 'failed'
    if (ticketBox) ticketBox.hidden = state !== 'ticket'
  }

  /** Ответ человек уже видел: запоминаем время просмотра и гасим точку в списке. */
  function rememberSeen(t: TicketDetail): void {
    const last = t.messages.at(-1)
    const lastRow = msgs?.lastElementChild
    if (!last || !scrollBox || !lastRow || panel?.hidden || view !== 'detail' || openId !== t.id
        || document.visibilityState !== 'visible' || !lastRow.getClientRects().length) return
    const row = lastRow.getBoundingClientRect()
    const box = scrollBox.getBoundingClientRect()
    if (Math.min(box.bottom, row.bottom, window.innerHeight) <= Math.max(box.top, row.top, 0)) return
    if (scrollBox.scrollHeight - scrollBox.scrollTop - scrollBox.clientHeight >= 24) return
    const next = markSeen(seen, t.id, last.createdAt, undefined, last.id)
    if (next === seen) return
    seen = next
    writeSeenStore({ since, seen })
  }

  function rememberShown(): void {
    if (!shown) return
    const previous = seen
    rememberSeen(shown)
    if (previous !== seen) renderList()
  }

  /** Список узнаёт новое состояние обращения из переписки (статус, время, превью); не было в списке — добавляется. */
  function syncListFrom(t: TicketDetail): void {
    const next = toTicket(t)
    tickets = tickets.some((x) => x.id === t.id) ? tickets.map((x) => (x.id === t.id ? next : x)) : mergeTickets([next], tickets)
  }

  /** Читает переписку; `silent` — не гасить уже показанное (после ответа и по таймеру). */
  async function loadTicket(id: string, silent: boolean): Promise<void> {
    const me = ++detailRun
    if (!silent) detailState('loading')
    try {
      const res = await call(`/tickets/${encodeURIComponent(id)}`)
      if (me !== detailRun) return
      if (!res.ok && supportErrorKind(res.status, res.data) === 'unauthorized') return onSessionLost()
      const detail = res.ok ? readTicketDetail(res.data) : null
      if (!detail || detail.id !== id) throw new Error(`support: карточка ${res.status}`)
      // сначала показать блок: у скрытого нет высоты, и прокрутка вниз не сработает
      detailState('ticket')
      const first = detail.messages[0]?.id
      const overlap = first === undefined ? -1 : shown?.messages.findIndex((m) => m.id === first) ?? -1
      if (shown?.id === id && overlap > 0) {
        renderTicket({ ...detail, nextBefore: shown.nextBefore, messages: [...shown.messages.slice(0, overlap), ...detail.messages] })
      } else {
        renderTicket(detail)
      }
      // Пока карточка не открыта, ещё одна 401 или повторное чтение не должны стереть черновик.
      if (waiting?.id === id) {
        if (!shownClosed) {
          restoreText(reply, waiting)
          if (scrollBox) scrollBox.scrollTop = waiting.scroll
        }
        waiting = null
      }
      syncListFrom(detail)
      rememberSeen(detail)
      renderList()
    } catch (err) {
      if (me !== detailRun) return
      console.warn('account: обращение не открылось', err)
      if (!silent) {
        setText(detailFailedText, s.detailFailed)
        detailState('failed')
      }
    }
  }

  async function loadOlder(): Promise<void> {
    if (!shown?.nextBefore || loadingOlder || !openId) return
    const id = openId
    const cursor = shown.nextBefore
    const generation = selection
    detailRun++
    loadingOlder = true
    if (olderButton) olderButton.disabled = true
    setText(olderError, '')
    try {
      const res = await call(`/tickets/${encodeURIComponent(id)}?before=${encodeURIComponent(cursor)}`)
      if (generation !== selection || shown?.id !== id) return
      if (!res.ok && supportErrorKind(res.status, res.data) === 'unauthorized') return onSessionLost()
      const older = res.ok ? readTicketDetail(res.data) : null
      if (!older) throw new Error(`support: история ${res.status}`)
      const loaded = new Set(shown.messages.map((m) => m.id))
      const messages = [...older.messages.filter((m) => m.id === undefined || !loaded.has(m.id)), ...shown.messages]
      renderTicket({ ...shown, nextBefore: older.nextBefore, messages }, true)
    } catch (err) {
      if (generation !== selection) return
      console.warn('account: история не загрузилась', err)
      setText(olderError, s.errors.network)
    } finally {
      if (generation === selection) {
        loadingOlder = false
        if (olderButton) olderButton.disabled = false
      }
    }
  }

  async function openTicket(id: string, userAction = true): Promise<void> {
    invalidateDetail()
    if (waiting?.id !== id) waiting = null
    openId = id
    reply?.reset()
    replyFiles?.clear()
    ;[replyTextError, replyError].forEach((e) => setText(e, ''))
    pending = null
    syncReply()
    if (userAction) writeHash(id)
    setView('detail', userAction ? q('[data-sup-view="detail"] [data-sup-back]') : null, userAction)
    renderList()
    await loadTicket(id, false)
  }

  /** Раз в 20 с: открытое незакрытое обращение, пока вкладка браузера и вкладка кабинета видны. */
  function poll(): void {
    if (document.visibilityState !== 'visible' || !panel || panel.hidden) return
    if (view !== 'detail' || openId === null || shownClosed || replySending || loadingOlder) return
    void loadTicket(openId, true)
  }

  async function sendReply(): Promise<void> {
    if (!reply || replySending || openId === null) return
    ;[replyTextError, replyError].forEach((e) => setText(e, ''))
    const text = field(reply, 'text')
    const problem = formProblem({ text, files: replyFiles?.count() ?? 0, filesFailed: replyFiles?.failed() ?? 0, logCode: '' })
    if (problem) return showProblem(problem, { text: replyTextError, code: null, form: replyError })

    const id = openId
    const generation = selection
    const isCurrent = () => selection === generation && view === 'detail' && openId === id
    replySending = true
    syncReply()
    try {
      const ids = replyFiles?.ids() ?? []
      const res = await call(`/tickets/${encodeURIComponent(id)}/messages`, {
        method: 'POST',
        body: { text: text.trim(), ...(ids.length > 0 ? { files: ids } : {}) },
      })
      if (!isCurrent()) return
      if (res.ok) {
        reply.reset()
        replyFiles?.clear()
        await loadTicket(id, true)
        return
      }
      const kind = supportErrorKind(res.status, res.data)
      if (kind === 'unauthorized') return onSessionLost()
      if (kind === 'closed') void loadTicket(id, true)
      setText(replyError, s.errors[kind === 'blocked' || kind === 'too_many' || kind === 'closed' ? kind : 'generic'])
    } catch (err) {
      if (!isCurrent()) return
      console.warn('account: ответ не отправился', err)
      setText(replyError, s.errors.network)
    } finally {
      if (isCurrent()) {
        replySending = false
        syncReply()
      }
    }
  }

  // ---- события ----

  qa('[data-sup-filter]').forEach((b) =>
    b.addEventListener('click', () => {
      filter = (b.dataset.supFilter as TicketFilter) ?? 'all'
      renderList()
    }),
  )
  qa('[data-sup-new]').forEach((b) => b.addEventListener('click', openCompose))
  qa('[data-sup-kind]').forEach((b) => b.addEventListener('click', () => setKind(b.dataset.supKind as TicketKind, true)))
  qa('[data-sup-back]').forEach((b) => b.addEventListener('click', toIdle))
  q('[data-sup-cancel]')?.addEventListener('click', toIdle)
  q('[data-sup-retry]')?.addEventListener('click', () => void load())
  q('[data-sup-detail-retry]')?.addEventListener('click', () => openId && void loadTicket(openId, false))
  scrollBox?.addEventListener('scroll', rememberShown, { passive: true })
  olderButton?.addEventListener('click', () => void loadOlder())
  moreBtn?.addEventListener('click', () => void loadMore())
  form?.querySelector('textarea')?.addEventListener('input', () => {
    if (faqTimer !== null) clearTimeout(faqTimer)
    faqTimer = setTimeout(updateFaq, FAQ_DELAY_MS)
  })
  form?.addEventListener('submit', (e) => {
    e.preventDefault()
    startSend('compose')
  })
  reply?.addEventListener('submit', (e) => {
    e.preventDefault()
    startSend('reply')
  })

  // Вернулись на вкладку браузера: сразу свежая переписка и список, не дожидаясь таймера.
  function refresh(): void {
    if (document.visibilityState !== 'visible' || !ready || !panel || panel.hidden) return
    if (view === 'detail' && openId !== null && !shownClosed && !replySending && !loadingOlder) void loadTicket(openId, true)
    void refreshList()
  }

  // Ссылку #support/<id> вставили или поменяли руками, пока вкладка открыта.
  window.addEventListener('hashchange', () => {
    if (!ready || parseTabHash(location.hash) !== 'support') return
    const id = parseSupportHash(location.hash)
    if (id === openId) return
    if (id) void openTicket(id, false)
    else toIdle()
  })
  // Повторный клик по своей вкладке не стирает хэш открытой карточки (см. initTabs); возврат с другой вкладки — восстанавливает.
  q('[data-tab="support"]')?.addEventListener('click', () => {
    if (ready && openId !== null) writeHash(openId)
  })

  /** Сессии нет: из памяти уходит всё, что относилось к прошлому человеку. */
  function reset(): void {
    run++
    invalidateDetail()
    tickets = []
    nextBefore = null
    moreFailedOnce = false
    ready = false
    waiting = null
    openId = null
    composeKind = null
    shownClosed = false
    sending = false
    pending = null
    filter = 'all'
    seen = {}
    since = 0
    try { localStorage.removeItem(SEEN_KEY) } catch { /* хранилище закрыто */ }
    if (faqTimer !== null) clearTimeout(faqTimer)
    list?.replaceChildren()
    msgs?.replaceChildren()
    ticketHead?.replaceChildren()
    faqList?.replaceChildren()
    form?.reset()
    reply?.reset()
    composeFiles?.clear()
    replyFiles?.clear()
    setKind(null, false)
    ;[textError, codeError, formError, replyTextError, replyError].forEach((e) => setText(e, ''))
    showState('loading')
    setView('idle')
  }

  return { load, reset, snapshot, refresh }
}
