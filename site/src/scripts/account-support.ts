// Живая часть вкладки «Поддержка» кабинета (docs/WEB_ACCOUNT.md Э6): список обращений страницами, форма нового
// обращения (поддержка / баг / идея), карточка с перепиской и ответом. Три вида на одном месте — список, форма,
// карточка; открытая карточка лежит в хэше (`#support/<id>`), чтобы перезагрузка вернула туда же. Разбор ответов,
// проверка формы и ошибки — `lib/account-support.ts` (покрыто тестами). Данные сервера — только textContent.
import { parseTabHash } from '../lib/account'
import {
  MAX_FILES,
  PAGE_SIZE,
  defaultPlatform,
  formProblem,
  mergeTickets,
  parseSupportHash,
  readCreatedId,
  readTicketDetail,
  readTicketPage,
  sectionOf,
  supportErrorKind,
  supportHash,
  ticketBody,
  ticketsQuery,
  type FormProblem,
  type Section,
  type Ticket,
  type TicketDetail,
  type TicketKind,
  type TicketPlatform,
  type TicketTopic,
} from '../lib/account-support'
import { createUploader, type Uploader } from './account-support-upload'
import { messageItem, statusPill, ticketMeta, ticketRow, ticketTitle, type SupportStrings } from './account-support-render'

export interface SupportView {
  load: () => Promise<void>
  reset: () => void
}

interface Reply {
  readonly ok: boolean
  readonly status: number
  readonly data: unknown
}

type ViewName = 'list' | 'compose' | 'detail'

/** Сколько страниц подряд листаем, чтобы найти обращения нужного сегмента: сервер отдаёт все вперемешку. */
const MAX_FILL_PAGES = 5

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

export function initSupport(root: HTMLElement, onSessionLost: () => void): SupportView {
  const raw = root.querySelector('[data-sup-strings]')?.textContent
  if (!raw) return { load: async () => {}, reset: () => {} }
  const s = JSON.parse(raw) as SupportStrings
  const q = <T extends HTMLElement>(selector: string): T | null => root.querySelector<T>(selector)
  const qa = <T extends HTMLElement>(selector: string): T[] => [...root.querySelectorAll<T>(selector)]

  const loading = q('[data-sup-loading]')
  const failed = q('[data-sup-failed]')
  const body = q('[data-sup-body]')
  const views = new Map<ViewName, HTMLElement>()
  qa('[data-sup-view]').forEach((v) => views.set(v.dataset.supView as ViewName, v))

  const list = q('[data-sup-list]')
  const empty = q('[data-sup-empty]')
  const more = q('[data-sup-more]')
  const moreError = q('[data-sup-more-error]')
  const moreBtn = q<HTMLButtonElement>('[data-sup-more-btn]')

  const form = q<HTMLFormElement>('[data-sup-form]')
  const formTitle = q('[data-sup-form-title]')
  const textLabel = q('[data-sup-text-label]')
  const textError = q('[data-sup-text-error]')
  const codeError = q('[data-sup-code-error]')
  const formError = q('[data-sup-form-error]')
  const submit = q<HTMLButtonElement>('[data-sup-submit]')

  const detailLoading = q('[data-sup-detail-loading]')
  const detailFailed = q('[data-sup-detail-failed]')
  const detailFailedText = q('[data-sup-detail-failed-text]')
  const ticketBox = q('[data-sup-ticket]')
  const ticketTitleEl = q('[data-sup-ticket-title]')
  const ticketMetaEl = q('[data-sup-ticket-meta]')
  const msgs = q('[data-sup-msgs]')
  const closed = q('[data-sup-closed]')
  const reply = q<HTMLFormElement>('[data-sup-reply]')
  const replyTextError = q('[data-sup-reply-text-error]')
  const replyError = q('[data-sup-reply-error]')
  const replySubmit = q<HTMLButtonElement>('[data-sup-reply-submit]')

  let section: Section = 'support'
  let mode: TicketKind = 'support'
  let tickets: Ticket[] = []
  let nextBefore: string | null = null
  let moreFailedOnce = false
  let ready = false
  let openId: string | null = null
  /** Номера запросов: ответ устаревшего (выход, другое обращение) ничего не рисует. */
  let run = 0
  let detailRun = 0
  let sending = false
  let pending: 'compose' | 'reply' | null = null

  // ---- вложения ----

  const template = q<HTMLTemplateElement>('[data-sup-attach]')
  function mountUploader(name: 'compose' | 'reply', onChange: () => void): Uploader | null {
    const mount = q(`[data-sup-attach-mount="${name}"]`)
    if (!mount || !template) return null
    mount.append(template.content.cloneNode(true))
    return createUploader(mount, s.upload, { lang: s.lang, onChange, onSessionLost })
  }
  const composeFiles = mountUploader('compose', () => onFilesChange('compose'))
  const replyFiles = mountUploader('reply', () => onFilesChange('reply'))

  // ---- виды и хэш ----

  const visible = (): Ticket[] => tickets.filter((t) => sectionOf(t.kind) === section)

  function writeHash(id: string | null): void {
    if (parseTabHash(location.hash) !== 'support' && location.hash !== '') return
    const next = supportHash(id)
    if (location.hash !== next) history.replaceState(history.state, '', `${location.pathname}${location.search}${next}`)
  }

  function setView(name: ViewName, focus: HTMLElement | null = null): void {
    views.forEach((el, key) => (el.hidden = key !== name))
    focus?.focus()
  }

  function showState(state: 'loading' | 'failed' | 'body'): void {
    if (loading) loading.hidden = state !== 'loading'
    if (failed) failed.hidden = state !== 'failed'
    if (body) body.hidden = state !== 'body'
  }

  // ---- список ----

  function renderList(): void {
    const items = visible()
    list?.replaceChildren(...items.map((t) => ticketRow(t, s, (id) => void openTicket(id))))
    if (list) list.hidden = items.length === 0
    setText(empty, items.length === 0 && nextBefore === null ? s.empty[section] : '')
    qa('[data-sup-section]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.supSection === section)))
    qa('[data-sup-for]').forEach((b) => (b.hidden = b.dataset.supFor !== section))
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

  /** Подгружает страницы, пока в выбранном сегменте не станет больше обращений, чем было (или курсор не кончится). */
  async function fillFrom(before: string | null, base: Ticket[], me: number): Promise<'ok' | 'lost' | 'stale'> {
    let shown = base
    let cursor = before
    const had = base.filter((t) => sectionOf(t.kind) === section).length
    for (let pages = 0; pages < MAX_FILL_PAGES; pages++) {
      const page = await fetchPage(cursor)
      if (me !== run) return 'stale'
      if (page === 'lost') return 'lost'
      if (!page) throw new Error('support: неверный ответ')
      shown = mergeTickets(shown, page.items)
      // курсор не сдвинулся — страницы кончились, иначе «Показать ещё» крутилось бы вечно
      cursor = page.items.length > 0 ? page.nextBefore : null
      tickets = shown
      nextBefore = cursor
      if (cursor === null || visible().length > had) break
    }
    return 'ok'
  }

  async function load(): Promise<void> {
    const me = ++run
    showState('loading')
    try {
      tickets = []
      nextBefore = null
      const res = await fillFrom(null, [], me)
      if (res === 'stale') return
      if (res === 'lost') return onSessionLost()
      moreFailedOnce = false
      ready = true
      renderList()
      showState('body')
      const id = parseSupportHash(location.hash)
      if (id) void openTicket(id, false)
      else setView('list')
    } catch (err) {
      if (me !== run) return
      console.warn('account: обращения не загрузились', err)
      showState('failed')
    }
  }

  /** Тихо перечитывает первую страницу при возврате к списку: статусы могли поменяться. */
  async function refreshList(): Promise<void> {
    const me = ++run
    try {
      const res = await fillFrom(null, [], me)
      if (res === 'lost') return onSessionLost()
      if (res === 'ok') renderList()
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
      const res = await fillFrom(nextBefore, tickets, me)
      if (res === 'stale') return
      if (res === 'lost') return onSessionLost()
      moreFailedOnce = false
    } catch (err) {
      if (me !== run) return
      console.warn('account: следующая страница обращений не загрузилась', err)
      moreFailedOnce = true
    }
    renderList()
  }

  function backToList(): void {
    openId = null
    detailRun++
    writeHash(null)
    setView('list', q('[data-sup-section][aria-pressed="true"]'))
    void refreshList()
  }

  // ---- форма нового обращения ----

  function openCompose(kind: TicketKind): void {
    mode = kind
    form?.reset()
    composeFiles?.clear()
    ;[textError, codeError, formError].forEach((e) => setText(e, ''))
    setText(formTitle, s.titles[kind])
    setText(textLabel, s.textLabels[kind])
    qa('[data-sup-modes]').forEach((e) => (e.hidden = !(e.dataset.supModes ?? '').split(' ').includes(kind)))
    const platform = defaultPlatform(navigator.userAgent, navigator.maxTouchPoints)
    const radio = form?.querySelector<HTMLInputElement>(`input[name="platform"][value="${platform}"]`)
    if (radio) radio.checked = true
    pending = null
    syncCompose()
    setView('compose', form?.querySelector('textarea') ?? null)
  }

  const field = (f: HTMLFormElement, name: string): string => (f.elements.namedItem(name) as HTMLInputElement | RadioNodeList | null)?.value ?? ''

  function syncCompose(): void {
    if (!submit) return
    const waiting = pending === 'compose' && composeFiles?.busy()
    submit.disabled = sending || !!waiting
    submit.textContent = sending ? s.sending : waiting ? s.waitingFiles : s.send
  }

  function syncReply(): void {
    if (!replySubmit) return
    const waiting = pending === 'reply' && replyFiles?.busy()
    replySubmit.disabled = sending || !!waiting
    replySubmit.textContent = sending ? s.sending : waiting ? s.waitingFiles : s.send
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
    if (!form || sending) return
    ;[textError, codeError, formError].forEach((e) => setText(e, ''))
    const text = field(form, 'text')
    const logCode = mode === 'idea' ? '' : field(form, 'log_code')
    const problem = formProblem({ text, files: composeFiles?.count() ?? 0, filesFailed: composeFiles?.failed() ?? 0, logCode })
    if (problem) return showProblem(problem, { text: textError, code: codeError, form: formError })

    sending = true
    syncCompose()
    try {
      const res = await call('/tickets', {
        method: 'POST',
        body: ticketBody({
          kind: mode,
          topic: (mode === 'support' ? field(form, 'topic') || null : null) as TicketTopic | null,
          platform: (field(form, 'platform') || null) as TicketPlatform | null,
          text,
          logCode,
          fileIds: composeFiles?.ids() ?? [],
        }),
      })
      const id = res.ok ? readCreatedId(res.data) : null
      if (res.ok && id) {
        form.reset()
        composeFiles?.clear()
        await openTicket(id)
        return
      }
      const kind = supportErrorKind(res.status, res.data)
      if (kind === 'unauthorized') return onSessionLost()
      if (kind === 'log_code_unknown') setText(codeError, s.errors.log_code_unknown)
      else setText(formError, s.errors[kind === 'blocked' || kind === 'too_many' ? kind : 'generic'])
    } catch (err) {
      console.warn('account: обращение не отправилось', err)
      setText(formError, s.errors.network)
    } finally {
      sending = false
      syncCompose()
    }
  }

  // ---- карточка ----

  function renderTicket(t: TicketDetail): void {
    setText(ticketTitleEl, ticketTitle(t, s))
    if (ticketMetaEl) {
      const meta = document.createElement('span')
      meta.textContent = ticketMeta(t, s)
      ticketMetaEl.replaceChildren(meta, statusPill(t.status, s))
    }
    msgs?.replaceChildren(...t.messages.map((m) => messageItem(m, s)))
    const isClosed = t.status === 'closed'
    setText(closed, isClosed ? s.closedNote : '')
    if (reply) reply.hidden = isClosed
  }

  function detailState(state: 'loading' | 'failed' | 'ticket'): void {
    if (detailLoading) detailLoading.hidden = state !== 'loading'
    if (detailFailed) detailFailed.hidden = state !== 'failed'
    if (ticketBox) ticketBox.hidden = state !== 'ticket'
  }

  /** Читает карточку; `silent` — не гасить уже показанное (после ответа). */
  async function loadTicket(id: string, silent: boolean): Promise<void> {
    const me = ++detailRun
    if (!silent) detailState('loading')
    try {
      const res = await call(`/tickets/${encodeURIComponent(id)}`)
      if (me !== detailRun) return
      if (!res.ok && supportErrorKind(res.status, res.data) === 'unauthorized') return onSessionLost()
      const detail = res.ok ? readTicketDetail(res.data) : null
      if (!detail) throw new Error(`support: карточка ${res.status}`)
      renderTicket(detail)
      detailState('ticket')
    } catch (err) {
      if (me !== detailRun) return
      console.warn('account: обращение не открылось', err)
      if (!silent) {
        setText(detailFailedText, s.detailFailed)
        detailState('failed')
      }
    }
  }

  async function openTicket(id: string, write = true): Promise<void> {
    openId = id
    reply?.reset()
    replyFiles?.clear()
    ;[replyTextError, replyError].forEach((e) => setText(e, ''))
    pending = null
    syncReply()
    if (write) writeHash(id)
    setView('detail', q('[data-sup-view="detail"] [data-sup-back]'))
    await loadTicket(id, false)
  }

  async function sendReply(): Promise<void> {
    if (!reply || sending || openId === null) return
    ;[replyTextError, replyError].forEach((e) => setText(e, ''))
    const text = field(reply, 'text')
    const problem = formProblem({ text, files: replyFiles?.count() ?? 0, filesFailed: replyFiles?.failed() ?? 0, logCode: '' })
    if (problem) return showProblem(problem, { text: replyTextError, code: null, form: replyError })

    const id = openId
    sending = true
    syncReply()
    try {
      const ids = replyFiles?.ids() ?? []
      const res = await call(`/tickets/${encodeURIComponent(id)}/messages`, {
        method: 'POST',
        body: { text: text.trim(), ...(ids.length > 0 ? { files: ids } : {}) },
      })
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
      console.warn('account: ответ не отправился', err)
      setText(replyError, s.errors.network)
    } finally {
      sending = false
      syncReply()
    }
  }

  // ---- события ----

  qa('[data-sup-section]').forEach((b) =>
    b.addEventListener('click', () => {
      section = b.dataset.supSection === 'bug' ? 'bug' : 'support'
      moreFailedOnce = false
      renderList()
      // в этом сегменте пусто, а страницы ещё есть — ищем дальше
      if (visible().length === 0 && nextBefore !== null) void loadMore()
    }),
  )
  qa('[data-sup-new]').forEach((b) => b.addEventListener('click', () => openCompose((b.dataset.supNew as TicketKind) ?? 'support')))
  qa('[data-sup-back]').forEach((b) => b.addEventListener('click', backToList))
  q('[data-sup-retry]')?.addEventListener('click', () => void load())
  q('[data-sup-detail-retry]')?.addEventListener('click', () => openId && void loadTicket(openId, false))
  moreBtn?.addEventListener('click', () => void loadMore())
  form?.addEventListener('submit', (e) => {
    e.preventDefault()
    startSend('compose')
  })
  reply?.addEventListener('submit', (e) => {
    e.preventDefault()
    startSend('reply')
  })

  // Ссылку #support/<id> вставили или поменяли руками, пока вкладка открыта.
  window.addEventListener('hashchange', () => {
    if (!ready || parseTabHash(location.hash) !== 'support') return
    const id = parseSupportHash(location.hash)
    if (id === openId) return
    if (id) void openTicket(id, false)
    else backToList()
  })
  // Повторный клик по своей вкладке не стирает хэш открытой карточки (см. initTabs); возврат с другой вкладки — восстанавливает.
  q('[data-tab="support"]')?.addEventListener('click', () => {
    if (ready && openId !== null) writeHash(openId)
  })

  /** Сессии нет: из памяти уходит всё, что относилось к прошлому человеку. */
  function reset(): void {
    run++
    detailRun++
    tickets = []
    nextBefore = null
    moreFailedOnce = false
    ready = false
    openId = null
    sending = false
    pending = null
    list?.replaceChildren()
    msgs?.replaceChildren()
    form?.reset()
    reply?.reset()
    composeFiles?.clear()
    replyFiles?.clear()
    section = 'support'
    showState('loading')
    setView('list')
  }

  return { load, reset }
}
