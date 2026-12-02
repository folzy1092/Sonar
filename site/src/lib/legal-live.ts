// Продавец и контакты на юр-страницах — с сервера (`GET /api/config` → `legal`, правятся в админке «Настройки»),
// а не хардкодом: сменился контакт или появился продавец — сайт пересобирать не надо. Нет ответа — остаётся текст
// по умолчанию из `content/legal.ts`.

export interface LegalLive {
  readonly seller: string
  readonly country: string
  readonly regId: string
  readonly contact: string
  readonly refundContact: string
  /** ISO-день последней правки юр-данных в админке; пусто — не правились. */
  readonly updated: string
}

export interface ContactLink {
  readonly text: string
  readonly href: string
}

/** Контакт по умолчанию — бот поддержки; пока он не сменился, на странице остаётся текст с кнопкой «Баг / Идея».
 *  Менять вместе с `legal_contact` в server/sonar/admin/prefs.py. */
export const DEFAULT_CONTACT = '@SonarMusicApp'

const FIELD_MAX = 200
// Те же правила — `CONTACT_RE` в server/sonar/admin/prefs.py, менять в обоих.
const TG_RE = /^@([A-Za-z0-9_]{5,32})$/
const MAIL_RE = /^[^@\s<>"']+@[^@\s<>"']+\.[A-Za-z]{2,}$/
const HTTPS_RE = /^https:\/\/[^\s<>"']+$/
const ISO_DAY_RE = /^\d{4}-\d{2}-\d{2}$/

function field(raw: Record<string, unknown>, key: string): string {
  const v = raw[key]
  return typeof v === 'string' ? v.trim().slice(0, FIELD_MAX) : ''
}

/** Разбор ответа `/api/config`: без блока `legal` — `null`, кривые поля — пустые строки. */
export function readLegal(config: unknown): LegalLive | null {
  if (!config || typeof config !== 'object') return null
  const raw = (config as Record<string, unknown>).legal
  if (!raw || typeof raw !== 'object') return null
  const legal = raw as Record<string, unknown>
  const contact = field(legal, 'contact') || DEFAULT_CONTACT
  return {
    seller: field(legal, 'seller'),
    country: field(legal, 'country'),
    regId: field(legal, 'reg_id'),
    contact,
    refundContact: field(legal, 'refund_contact') || contact,
    updated: ISO_DAY_RE.test(field(legal, 'updated')) ? field(legal, 'updated') : '',
  }
}

/** Дата редакции на странице: правка юр-данных в админке новее даты текста — показываем её. */
export function editionDate(base: string, legal: LegalLive): string | null {
  return legal.updated && legal.updated > base ? legal.updated : null
}

/** Контакт → ссылка: `@ник` — Telegram, почта — `mailto:`, `https://` — как есть. Остальное ссылкой не делаем. */
export function contactLink(contact: string): ContactLink | null {
  const tg = TG_RE.exec(contact)
  if (tg) return { text: contact, href: `https://t.me/${tg[1]}` }
  if (MAIL_RE.test(contact)) return { text: contact, href: `mailto:${contact}` }
  if (HTTPS_RE.test(contact)) return { text: contact.replace(/^https:\/\//, '').replace(/\/$/, ''), href: contact }
  return null
}

/** Подменять текст про контакт — только когда он отличается от бота по умолчанию и годится в ссылку. */
export function isCustomContact(contact: string): boolean {
  return contact !== DEFAULT_CONTACT && contactLink(contact) !== null
}

export type LiveKind = 'seller' | 'contact' | 'refund'

/** Шаблоны строк (уже переведённые) — со страницы, в JSON рядом с документом. */
export interface LiveStrings {
  readonly seller: string
  readonly country: string
  readonly regId: string
  readonly claims: string
  readonly contact: string
  readonly refund: string
  /** «Редакция от {date}» — для даты в шапке, если юр-данные правились позже текста. */
  readonly date: string
}

export interface LiveLine {
  readonly template: string
  readonly vars: Readonly<Record<string, string>>
}

export type LivePart = { readonly text: string } | { readonly link: ContactLink }

/** Что показать вместо текста по умолчанию; `null` — оставить как есть. */
export function liveLines(kind: LiveKind, legal: LegalLive, s: LiveStrings): readonly LiveLine[] | null {
  if (kind === 'contact') return isCustomContact(legal.contact) ? [{ template: s.contact, vars: { contact: legal.contact } }] : null
  if (kind === 'refund') {
    return isCustomContact(legal.refundContact) ? [{ template: s.refund, vars: { contact: legal.refundContact } }] : null
  }
  if (kind !== 'seller' || !legal.seller) return null
  const vars = { name: legal.seller, country: legal.country, id: legal.regId, contact: legal.contact }
  return [
    s.seller,
    ...(legal.country ? [s.country] : []),
    ...(legal.regId ? [s.regId] : []),
    s.claims,
  ].map((template) => ({ template, vars }))
}

/** Строка → куски текста и ссылка на контакт; подстановки — только текстом, без разметки. */
export function liveParts(line: LiveLine): readonly LivePart[] {
  return line.template
    .split(/(\{\w+\})/)
    .filter(Boolean)
    .map((chunk): LivePart => {
      const key = /^\{(\w+)\}$/.exec(chunk)?.[1]
      if (!key) return { text: chunk }
      const value = line.vars[key] ?? ''
      const link = key === 'contact' ? contactLink(value) : null
      return link ? { link } : { text: value }
    })
}
