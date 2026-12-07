// Строки вкладки «Поддержка»: строка списка и пузырь переписки (docs/WEB_ACCOUNT.md Э6). Только createElement и
// textContent — текст обращений приходит с сервера и в разметку как HTML не попадает никогда.
import {
  sizeLabel,
  statusLabel,
  ticketDate,
  type SizeUnits,
  type StatusLabels,
  type Ticket,
  type TicketKind,
  type TicketMessage,
  type TicketPlatform,
  type TicketTopic,
  type SupportFile,
} from '../lib/account-support'
import type { UploadStrings } from './account-support-upload'
import type { Lang } from '../i18n'

export interface SupportStrings {
  lang: Lang
  kinds: Record<TicketKind, string>
  topics: Record<TicketTopic, string>
  platforms: Record<TicketPlatform, string>
  status: StatusLabels
  titles: Record<TicketKind, string>
  textLabels: Record<TicketKind, string>
  empty: { support: string; bug: string }
  you: string
  staff: string
  telegramFile: string
  download: string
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
  upload: UploadStrings
}

const el = <K extends keyof HTMLElementTagNameMap>(tag: K, className: string, text?: string): HTMLElementTagNameMap[K] => {
  const node = document.createElement(tag)
  node.className = className
  if (text !== undefined) node.textContent = text
  return node
}

/** «Оплата», у бага — «Баг», у идеи — «Идея»; поддержка без темы — «Обращение». */
export function ticketTitle(t: Pick<Ticket, 'kind' | 'topic'>, s: Pick<SupportStrings, 'kinds' | 'topics'>): string {
  return t.kind === 'support' && t.topic ? s.topics[t.topic] : s.kinds[t.kind]
}

export function statusPill(status: Ticket['status'], s: Pick<SupportStrings, 'status'>): HTMLSpanElement {
  const mod = status === 'answered' ? ' pill--ok' : status === 'closed' ? ' pill--quiet' : ''
  return el('span', `pill${mod}`, statusLabel(status, s.status))
}

/** «Платформа · дата обновления». */
export function ticketMeta(t: Ticket, s: SupportStrings): string {
  const parts = [t.platform ? s.platforms[t.platform] : '', ticketDate(t.updatedAt, s.lang)].filter(Boolean)
  return parts.join(' · ')
}

export function ticketRow(t: Ticket, s: SupportStrings, onOpen: (id: string) => void): HTMLLIElement {
  const top = el('span', 'ticket-row__top')
  top.append(el('span', 'ticket-row__title', ticketTitle(t, s)), statusPill(t.status, s))

  const open = el('button', 'ticket-open')
  open.type = 'button'
  open.append(top, el('span', 'ticket-row__meta', ticketMeta(t, s)))
  if (t.preview) open.append(el('p', 'ticket-row__preview', t.preview))
  open.addEventListener('click', () => onOpen(t.id))

  const li = el('li', 'ticket-row')
  li.append(open)
  return li
}

export const fileUrl = (id: string): string => `/api/web/support/files/${encodeURIComponent(id)}`

function fileItem(f: SupportFile, units: SizeUnits, lang: Lang, downloadLabel: string): HTMLLIElement {
  const link = el('a', 'link', f.name)
  link.href = fileUrl(f.id)
  link.download = f.name
  link.rel = 'noopener'
  link.setAttribute('aria-label', `${downloadLabel}: ${f.name}`)
  const li = el('li', 'msg__file')
  li.append(link, document.createTextNode(` · ${sizeLabel(f.size, units, lang)}`))
  return li
}

export function messageItem(m: TicketMessage, s: SupportStrings): HTMLLIElement {
  const who = el('span', 'msg__who')
  who.append(el('span', 'msg__name', m.author === 'user' ? s.you : s.staff), el('span', 'msg__time', ticketDate(m.createdAt, s.lang)))

  const li = el('li', `msg msg--${m.author}`)
  li.append(who)
  if (m.text) li.append(el('p', 'msg__text', m.text))
  if (m.files.length > 0) {
    const files = el('ul', 'msg__files')
    files.append(...m.files.map((f) => fileItem(f, s.upload.units, s.lang, s.download)))
    li.append(files)
  }
  if (m.telegramAttachment) li.append(el('p', 'msg__text muted', s.telegramFile))
  return li
}
