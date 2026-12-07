// Строки вкладки «Поддержка»: строка списка, шапка обращения и пузыри переписки (docs/WEB_ACCOUNT.md Э6, Э12). Только
// createElement и textContent: текст обращений приходит с сервера и в разметку как HTML не попадает никогда. Значки
// (клоны SVG из <template> панели) и адреса файлов собираются здесь же из наших, не серверных, строк.
import {
  mediaKind,
  sizeLabel,
  statusLabel,
  ticketDate,
  type SizeUnits,
  type StatusLabels,
  type SupportFile,
  type Ticket,
  type TicketDetail,
  type TicketFilter,
  type TicketKind,
  type TicketMessage,
  type TicketPlatform,
  type TicketTopic,
} from '../lib/account-support'
import type { FaqEntry } from '../lib/faq-suggest'
import type { UploadStrings } from './account-support-upload'
import type { Lang } from '../i18n'

export interface SupportStrings {
  lang: Lang
  /** «Проблема», «Баг», «Идея» — и как значок вида, и как запасной заголовок обращения без темы. */
  kinds: Record<TicketKind, string>
  kindHints: Record<TicketKind, string>
  topics: Record<TicketTopic, string>
  platforms: Record<TicketPlatform, string>
  status: StatusLabels
  filters: Record<TicketFilter, string>
  textLabels: Record<TicketKind, string>
  idle: { none: string; some: string }
  emptyFilter: string
  newReply: string
  staffName: string
  you: string
  telegramFile: string
  download: string
  logCode: string
  more: string
  moreLoading: string
  retry: string
  moreFailed: string
  send: string
  sending: string
  waitingFiles: string
  closedNote: string
  detailFailed: string
  maxText: number
  problems: Record<'empty' | 'too_long' | 'too_many_files' | 'bad_code' | 'files_failed', string>
  errors: Record<'blocked' | 'log_code_unknown' | 'closed' | 'too_many' | 'generic' | 'network', string>
  faq: { base: string; items: FaqEntry[] }
  upload: UploadStrings
}

/** Копия значка вида из `<template data-sup-icon>`; нет значка — `null`. */
export type IconFactory = (kind: TicketKind) => Node | null

const el = <K extends keyof HTMLElementTagNameMap>(tag: K, className: string, text?: string): HTMLElementTagNameMap[K] => {
  const node = document.createElement(tag)
  node.className = className
  if (text !== undefined) node.textContent = text
  return node
}

/** «Оплата», у бага — «Баг», у идеи — «Идея»; проблема без темы — «Проблема». */
export function ticketTitle(t: Pick<Ticket, 'kind' | 'topic'>, s: Pick<SupportStrings, 'kinds' | 'topics'>): string {
  return t.kind === 'support' && t.topic ? s.topics[t.topic] : s.kinds[t.kind]
}

export function statusPill(status: Ticket['status'], s: Pick<SupportStrings, 'status'>): HTMLSpanElement {
  return el('span', `pill pill--${status}`, statusLabel(status, s.status))
}

function kindBadge(kind: TicketKind, icon: IconFactory): HTMLSpanElement {
  const badge = el('span', `kind-badge kind-badge--${kind}`)
  badge.setAttribute('aria-hidden', 'true')
  const svg = icon(kind)
  if (svg) badge.append(svg)
  return badge
}

export interface RowOptions {
  readonly selected: boolean
  readonly isNew: boolean
  readonly icon: IconFactory
}

export function ticketRow(t: Ticket, s: SupportStrings, opts: RowOptions, onOpen: (id: string) => void): HTMLLIElement {
  const title = el('span', 'ticket-row__title', ticketTitle(t, s))
  const date = el('span', 'ticket-row__date', ticketDate(t.updatedAt, s.lang))
  const top = el('span', 'ticket-row__top')
  top.append(title, date)

  const foot = el('span', 'ticket-row__foot')
  foot.append(statusPill(t.status, s))
  if (opts.isNew) {
    const dot = el('span', 'ticket-row__dot')
    dot.title = s.newReply
    const label = el('span', 'sr-only', s.newReply)
    foot.append(dot, label)
  }

  const text = el('span', 'ticket-row__text')
  text.append(top)
  if (t.preview) text.append(el('span', 'ticket-row__preview', t.preview))
  text.append(foot)

  const open = el('button', 'ticket-open')
  open.type = 'button'
  if (opts.selected) open.setAttribute('aria-current', 'true')
  open.append(kindBadge(t.kind, opts.icon), text)
  open.addEventListener('click', () => onOpen(t.id))

  const li = el('li', 'ticket-row')
  li.append(open)
  return li
}

/** Шапка открытого обращения: вид и тема, затем платформа, статус, номер, код журнала. */
export function ticketHeader(d: TicketDetail, s: SupportStrings, icon: IconFactory): HTMLElement[] {
  const title = el('h3', 'ticket__title', ticketTitle(d, s))
  const id = el('span', 'ticket__id', `#${d.id}`)
  const top = el('div', 'ticket__top')
  top.append(kindBadge(d.kind, icon), title, id)

  const meta = el('p', 'ticket__meta')
  if (d.platform) meta.append(el('span', 'ticket__chip', s.platforms[d.platform]))
  meta.append(statusPill(d.status, s))
  meta.append(el('span', 'ticket__chip', ticketDate(d.createdAt, s.lang)))
  if (d.logCode) meta.append(el('span', 'ticket__chip ticket__code', `${s.logCode} ${d.logCode}`))
  return [top, meta]
}

export const fileUrl = (id: string): string => `/api/web/support/files/${encodeURIComponent(id)}`

function fileLine(f: SupportFile, units: SizeUnits, lang: Lang, downloadLabel: string): HTMLElement {
  const link = el('a', 'link', f.name)
  link.href = fileUrl(f.id)
  link.download = f.name
  link.rel = 'noopener'
  link.setAttribute('aria-label', `${downloadLabel}: ${f.name}`)
  const line = el('span', 'msg__file')
  line.append(link, document.createTextNode(` · ${sizeLabel(f.size, units, lang)}`))
  return line
}

/** Вложение: превью картинки, плеер видео или просто ссылка; под медиа всегда строка «имя · размер» со скачиванием. */
function fileItem(f: SupportFile, s: SupportStrings): HTMLLIElement {
  const li = el('li', 'msg__attach')
  const kind = mediaKind(f)
  if (kind === 'image') {
    const img = el('img', 'msg__img')
    img.src = fileUrl(f.id)
    img.alt = f.name
    img.loading = 'lazy'
    img.decoding = 'async'
    // сервер отдаёт файл как вложение: вкладка не откроется, ссылка просто скачивает
    const open = el('a', 'msg__open')
    open.href = fileUrl(f.id)
    open.download = f.name
    open.rel = 'noopener'
    open.setAttribute('aria-label', `${s.download}: ${f.name}`)
    open.append(img)
    // картинка не открылась (протухла, формат не тот): остаётся строка со ссылкой
    img.addEventListener('error', () => open.remove())
    li.append(open)
  } else if (kind === 'video') {
    const video = el('video', 'msg__video')
    video.src = fileUrl(f.id)
    video.controls = true
    video.preload = 'metadata'
    video.playsInline = true
    video.setAttribute('aria-label', f.name)
    li.append(video)
  }
  li.append(fileLine(f, s.upload.units, s.lang, s.download))
  return li
}

export function messageItem(m: TicketMessage, s: SupportStrings): HTMLLIElement {
  const who = el('span', 'msg__who')
  who.append(el('span', 'msg__name', m.author === 'user' ? s.you : s.staffName), el('time', 'msg__time', ticketDate(m.createdAt, s.lang)))

  const bubble = el('div', 'msg__bubble')
  if (m.text) bubble.append(el('p', 'msg__text', m.text))
  if (m.files.length > 0) {
    const files = el('ul', 'msg__files')
    files.append(...m.files.map((f) => fileItem(f, s)))
    bubble.append(files)
  }
  if (m.telegramAttachment) bubble.append(el('p', 'msg__text msg__tg', s.telegramFile))

  const li = el('li', `msg msg--${m.author}`)
  li.append(who, bubble)
  return li
}
