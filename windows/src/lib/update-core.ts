// Чистая логика автообновления (ROADMAP W6): сравнение версий Г.О.Ф, разбор `updates/changelog.json`
// и заметок релиза. Без Tauri — покрыто тестами. Подписи — на языке интерфейса (lib/i18n.svelte.ts).
import { currentDesktop } from './desktop-platform'
import { t } from './i18n.svelte'

/** Запись `updates/changelog.json`. `platform` нет — запись общая для всех клиентов. */
export interface ChangelogEntry {
  version: string
  date: string
  platform?: 'windows' | 'macos' | 'ios' | 'android'
  title?: string
  changes: string[]
  /** Те же пункты по разделам, если источник их различает (`new` / `fixed` в changelog.json, тип коммита у авто-патча). */
  sections?: ChangeSection[]
}

/** Версия без номера сборки CI: «0.5.0+12» → «0.5.0» (записи changelog.json ведутся по `X.Y.Z`). */
export const stripBuild = (version: string): string => version.replace(/\+.*$/, '')

/** Сравнение версий «1.2.3» (Г.О.Ф): <0 — a старше, 0 — равны, >0 — a новее. Номер сборки после «+» не учитывается. */
export function compareVersions(a: string, b: string): number {
  const parts = (v: string) => stripBuild(v).replace(/^v/, '').split(/[.-]/).map((p) => Number.parseInt(p, 10) || 0)
  const x = parts(a)
  const y = parts(b)
  for (let i = 0; i < Math.max(x.length, y.length, 3); i++) {
    const d = (x[i] ?? 0) - (y[i] ?? 0)
    if (d) return d
  }
  return 0
}

/** «Обязательное» обновление (админка «Сборки» → «Обязательно ниже», поле `minimum_version` ответа сервера): текущая
 * версия ниже минимальной. Нет поля или мусор — не обязательное. */
export function isMandatory(current: string, raw: unknown): boolean {
  if (raw && typeof raw === 'object' && (raw as Record<string, unknown>).pinned === true) return false
  const min = raw && typeof raw === 'object' ? (raw as Record<string, unknown>).minimum_version : null
  return typeof min === 'string' && /^\d+\.\d+\.\d+$/.test(min) && compareVersions(current, min) < 0
}

/** Бета-сборка: «0.2.0-beta.1», «0.2.0-rc1» и т.п. Стабильный канал такие не предлагает. */
export function isBeta(version: string): boolean {
  return /-(?:alpha|beta|rc|pre|dev)/i.test(version)
}

/** Записи истории, которые придут с обновлением: новее установленной и не новее найденной. */
export function pendingEntries(log: ChangelogEntry[], current: string, target: string): ChangelogEntry[] {
  return log.filter((e) => compareVersions(e.version, current) > 0 && compareVersions(e.version, target) <= 0)
}

const strings = (v: unknown): string[] => (Array.isArray(v) ? v.filter((c): c is string => typeof c === 'string' && !!c.trim()) : [])

/** Записи для текущей платформы и общие, новые сверху, без мусора. Кроме плоского `changes` читает `new` и `fixed` —
 *  как у iPhone (UpdateManifest.swift): такие пункты попадают в «Добавлено» и «Исправлено», а не в «Изменено». */
export function parseChangelog(raw: unknown, platform = currentDesktop): ChangelogEntry[] {
  if (!Array.isArray(raw)) return []
  const list: ChangelogEntry[] = []
  for (const r of raw) {
    if (!r || typeof r !== 'object') continue
    const e = r as ChangelogEntry & { new?: unknown; fixed?: unknown; removed?: unknown }
    if (typeof e.version !== 'string' || (e.platform && e.platform !== platform)) continue
    const added = strings(e.new)
    const fixed = strings(e.fixed)
    const removed = strings(e.removed)
    if (!Array.isArray(e.changes) && !added.length && !fixed.length && !removed.length) continue
    const plain = strings(e.changes)
    list.push({
      version: e.version,
      ...(e.platform ? { platform: e.platform } : {}),
      ...(typeof e.title === 'string' ? { title: e.title } : {}),
      date: typeof e.date === 'string' ? e.date : '',
      changes: [...added, ...plain, ...fixed, ...removed],
      ...(added.length || fixed.length || removed.length
        ? {
            sections: [
              { name: 'added', items: added },
              { name: 'changes', items: plain },
              { name: 'fixed', items: fixed },
              { name: 'removed', items: removed },
            ],
          }
        : {}),
    })
  }
  return list.sort((a, b) => compareVersions(b.version, a.version))
}

/** Ответ сервера `GET /api/updates/{platform}/history` (API.md §8) → записи истории, новые сверху. `sections` сервера
 *  (`added` / `changed` / `fixed` / `removed`) идут в разделы как есть; нет их (список коммитов CI) — раздел по типу коммита из `notes`,
 *  как у релизов GitHub. Ответ не тот или записей нет — `null`: вызывающий идёт к запасному источнику. */
export function parseServerHistory(raw: unknown, platform = currentDesktop): ChangelogEntry[] | null {
  const items = raw && typeof raw === 'object' ? (raw as { items?: unknown }).items : null
  if (!Array.isArray(items)) return null
  const list: ChangelogEntry[] = []
  for (const r of items) {
    if (!r || typeof r !== 'object') continue
    const e = r as { version?: unknown; published_at?: unknown; notes?: unknown; sections?: unknown }
    if (typeof e.version !== 'string' || !e.version) continue
    const given = e.sections && typeof e.sections === 'object' ? (e.sections as Record<string, unknown>) : {}
    let sections: ChangeSection[] = CHANGE_KINDS.map((name) => ({ name, items: strings(given[name]) }))
    if (!sections.some((s) => s.items.length)) {
      const found = releaseChanges(typeof e.notes === 'string' ? e.notes : '')
      sections = CHANGE_KINDS.map((kind) => ({ name: kind, items: found.filter((i) => i.kind === kind).map((i) => i.text) }))
    }
    if (!sections.some((s) => s.items.length)) continue
    const ms = typeof e.published_at === 'number' && Number.isFinite(e.published_at) ? e.published_at : null
    list.push({
      version: e.version,
      date: ms === null ? '' : new Date(ms).toISOString().slice(0, 10),
      platform,
      changes: sections.flatMap((s) => s.items),
      sections,
    })
  }
  return list.length || (raw as { notes_scope?: unknown }).notes_scope === 'steps' ? list.sort((a, b) => b.date.localeCompare(a.date)) : null
}

/** Раздел заметок версии: `name` — как назван в источнике («Новое», «Фиксы», «features» …). */
export interface ChangeSection {
  name: string
  items: string[]
}

/** Заметки одной версии для «Что нового». */
export interface ReleaseChanges {
  version: string
  sections: ChangeSection[]
}

export type ChangeKind = 'added' | 'changed' | 'fixed' | 'removed'

/** Порядок слияния (общий с iPhone и фикстурами): Добавлено → Изменено → Исправлено → Удалено. */
export const CHANGE_KINDS = ['added', 'changed', 'fixed', 'removed'] as const
/** Порядок показа на экране (решение владельца 2026-12-12): Добавлено, Исправлено, Изменено, Удалено. */
export const CHANGE_DISPLAY_ORDER = ['added', 'fixed', 'changed', 'removed'] as const

/** Объединённый раздел «Что нового». */
export interface MergedChanges {
  kind: ChangeKind
  items: string[]
}

// Названия разделов из changelog.json, GitHub-релизов и ответов сервера → четыре раздела экрана. Всё незнакомое — «Изменено».
// Менять в обоих местах: ios/Sonar/Update/UpdateManifest.swift (WhatsNew), общий пример — update-changes.fixture.json.
const ADDED_NAMES = new Set(['добавлено', 'добавлен', 'новое', 'новые функции', 'новинки', 'added', 'new', 'feature', 'features', 'feat'])
const REMOVED_NAMES = new Set(['удалено', 'удалены', 'удалённое', 'убрано', 'убраны', 'убрали', 'removed', 'remove', 'removals', 'deleted'])
const CHANGED_NAMES = new Set(['изменено', 'изменения', 'изменение', 'изменены', 'changed', 'changes', 'change'])
const FIXED_NAMES = new Set(['исправлено', 'исправления', 'исправление', 'исправлены', 'фиксы', 'фикс', 'баги', 'fixed', 'fixes', 'fix', 'bugfix', 'bugfixes'])

/** Раздел по названию, если оно известно; незнакомое — `null` (так отличают заголовок раздела от обычной строки). */
function knownSection(name: string): ChangeKind | null {
  const key = name.trim().replace(/[:.]+$/, '').toLowerCase()
  if (ADDED_NAMES.has(key)) return 'added'
  if (FIXED_NAMES.has(key)) return 'fixed'
  if (REMOVED_NAMES.has(key)) return 'removed'
  if (CHANGED_NAMES.has(key)) return 'changed'
  return null
}

export function sectionKind(name: string): ChangeKind {
  return knownSection(name) ?? 'changed'
}

/** Подпись раздела на языке интерфейса (всплывашка обновления и История версий). */
export function kindTitle(kind: ChangeKind): string {
  return kind === 'added' ? t('Добавлено') : kind === 'fixed' ? t('Исправлено') : kind === 'removed' ? t('Удалено') : t('Изменено')
}

const sameItem = (s: string) => s.trim().replace(/\s+/g, ' ').toLowerCase()

/** «Что нового» накопительно: все версии строго новее `installed` и не новее `target` (нет границы — не режем),
 *  пункты по разделам Добавлено → Изменено → Исправлено → Удалено, от новой версии к старой, одинаковые пункты (без учёта
 *  регистра и лишних пробелов) — один раз, пустые разделы не возвращаются. `entries` — от новой версии к старой. */
export function mergeChanges(entries: ReleaseChanges[], installed?: string | null, target?: string | null): MergedChanges[] {
  const buckets: Record<ChangeKind, string[]> = { added: [], changed: [], fixed: [], removed: [] }
  const seen: Record<ChangeKind, Set<string>> = { added: new Set(), changed: new Set(), fixed: new Set(), removed: new Set() }
  for (const e of entries) {
    if (installed && compareVersions(e.version, installed) <= 0) continue
    if (target && compareVersions(e.version, target) > 0) continue
    for (const s of e.sections) {
      const kind = sectionKind(s.name)
      for (const raw of s.items) {
        const item = raw.trim()
        if (!item || seen[kind].has(sameItem(item))) continue
        seen[kind].add(sameItem(item))
        buckets[kind].push(item)
      }
    }
  }
  return CHANGE_KINDS.filter((kind) => buckets[kind].length).map((kind) => ({ kind, items: buckets[kind] }))
}

/** Разделы в порядке показа на экране (Добавлено, Исправлено, Изменено, Удалено); пустые не возвращаются. */
export function displayGroups(groups: MergedChanges[]): MergedChanges[] {
  return CHANGE_DISPLAY_ORDER.map((kind) => ({ kind, items: groups.filter((g) => g.kind === kind).flatMap((g) => g.items) })).filter((g) => g.items.length)
}

/** Пункты одной записи истории по разделам, в порядке показа. */
export function entryGroups(e: ChangelogEntry): MergedChanges[] {
  return displayGroups(mergeChanges([entryChanges(e)]))
}

/** Запись истории → заметки версии: свои разделы или плоский список (`changes`). */
export function entryChanges(e: ChangelogEntry): ReleaseChanges {
  return { version: e.version, sections: e.sections ?? [{ name: 'changes', items: e.changes }] }
}

/** Экран обновления: что придёт с `current` до `target`. `log` — история от новой версии к старой; у найденной версии
 *  записи нет (сборка ещё не попала в историю) — вместо неё её заметки `notes` (с сервера). */
export function whatsNew(log: ChangelogEntry[], current: string, target: string, notes: string[] = []): MergedChanges[] {
  // та же версия, другая сборка (0.5.0 → 0.5.0+15): по версиям нового нет — показываем заметки сервера как есть
  if (stripBuild(target) === stripBuild(current)) {
    return mergeChanges([{ version: target, sections: [{ name: 'changes', items: notes }] }])
  }
  const records = log.map(entryChanges)
  if (notes.length && !records.some((r) => compareVersions(r.version, target) === 0)) {
    records.unshift({ version: target, sections: [{ name: 'changes', items: notes }] })
  }
  return mergeChanges(records, current, target)
}

/** Релиз GitHub (`/repos/…/releases`), нужные поля. */
export interface GhRelease {
  tag_name: string
  published_at?: string | null
  body?: string | null
  draft?: boolean
  prerelease?: boolean
}

/** История версий: записи `changelog.json` (с названиями) + каждый выпущенный релиз настольного клиента
 *  (авто-патчи с CI в changelog не попадают — их пункты берутся из заметок релиза). Новые сверху. */
export function mergeReleases(log: ChangelogEntry[], releases: GhRelease[], platform = currentDesktop): ChangelogEntry[] {
  const have = new Set(log.map((e) => e.version))
  const extra: ChangelogEntry[] = []
  for (const r of releases) {
    // тег CI — `windows-v0.5.363`; старые — `windows-v0.5.0+12`: у них номер сборки отбрасывается, сборки одной версии — одна запись
    const prefix = platform + '-v'
    if (!r.tag_name?.startsWith(prefix)) continue
    const m = /^(\d+\.\d+\.\d+[\w.-]*)(?:\+\d+)?$/.exec(r.tag_name.slice(prefix.length))
    if (!m || r.draft || have.has(m[1])) continue
    have.add(m[1])
    // авто-патч: заметки — сообщения коммитов; служебные (объявления сборок, доки) — мимо
    const items = releaseChanges(r.body).slice(0, 14)
    extra.push({
      version: m[1],
      date: (r.published_at ?? '').slice(0, 10),
      platform,
      changes: items.map((i) => i.text),
      sections: CHANGE_KINDS.map((kind) => ({ name: kind, items: items.filter((i) => i.kind === kind).map((i) => i.text) })),
    })
  }
  return [...log, ...extra].sort((a, b) => compareVersions(b.version, a.version))
}

/** Служебный коммит, а не изменение для людей: объявления сборок iOS, `[skip ci]`, слияния, доки и чистка. */
const SERVICE = /^(?:(?:updates|docs|tests?|chore|ci|build|style|refactor)(?:\([^)]*\))?!?:|Merge )|\[skip ci\]/i
/** Тип коммита в начале строки: `feat: `, `fix(ios): `, `perf!: `. */
const KIND = /^(?:feat|fix|perf|revert)(?:\([^)]*\))?!?:\s*/i

/** Строка заметок → пункт с разделом: служебное — `null`. Тип коммита снят (`feat` — добавлено, `fix` — исправлено,
 *  остальное — изменено); первая буква заглавная, только если срезали тип и вторая не заглавная («fix: сведение» →
 *  «Сведение», но «iPhone …» остаётся). Строка без типа — «Изменено» как есть. */
function parseNote(line: string): { kind: ChangeKind; text: string } | null {
  const text = line.trim()
  if (!text || SERVICE.test(text)) return null
  const m = KIND.exec(text)
  if (!m) return { kind: 'changed', text }
  let bare = text.slice(m[0].length).trim()
  if (!bare) return null
  const second = bare[1]
  if (!second || second === second.toLowerCase()) bare = bare.charAt(0).toUpperCase() + bare.slice(1)
  const type = /^[a-z]+/i.exec(text)?.[0].toLowerCase()
  return { kind: type === 'feat' ? 'added' : type === 'fix' ? 'fixed' : 'changed', text: bare }
}

/** Строка заметок → пункт истории версий: служебное — `null`, у остального снят тип коммита (см. `parseNote`). */
export function cleanChange(line: string): string | null {
  return parseNote(line)?.text ?? null
}

/** Заметки релиза → пункты с разделом. Под заголовком раздела («Добавлено:», «Удалено:») пункты идут в него; без
 *  заголовка — по типу коммита: `feat` — добавлено, `fix` — исправлено, остальное — изменено. */
export function releaseChanges(notes: string | undefined | null): { kind: ChangeKind; text: string }[] {
  return noteItems(notes).flatMap(({ section, text }) => {
    const p = parseNote(text)
    return p ? [{ kind: section ?? p.kind, text: p.text }] : []
  })
}

/** Заметки релиза → пункты для людей (история версий и «Что нового»): без служебных коммитов. */
export function releaseNotes(notes: string | undefined | null): string[] {
  return noteLines(notes).map(cleanChange).filter((c): c is string => c !== null)
}

const BULLET = /^\s*(?:[-*•]|\d+[.)])\s*/
/** Строка про установку сборки («Ставится через ESign…», «дальше Sonar обновляется сам») — не изменение. */
const INSTALL_LINE = /esign|feather|ставится через|обновляется сам/i

/** Заметки релиза (`notes`) → пункты с разделом, если он задан заголовком. Есть строки списка («- …», «• …», «1. …») —
 *  только они (вступление вроде «Sonar 0.4.0 (1197) для Windows. …» и инструкция установки отбрасываются); нет — все
 *  строки, кроме строк про установку. Строка без маркера, которую `sectionKind` узнаёт («Добавлено:», «Удалено»),
 *  — заголовок: следующие пункты идут в этот раздел. Без заголовков `section` — `null`.
 *  Менять в обоих местах: ios/Sonar/Update/UpdateManifest.swift (`WhatsNew.noteLines`). */
function noteItems(notes: string | undefined | null): { section: ChangeKind | null; text: string }[] {
  if (!notes) return []
  const all = notes
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter(Boolean)
  const hasList = all.some((l) => BULLET.test(l))
  const out: { section: ChangeKind | null; text: string }[] = []
  let section: ChangeKind | null = null
  for (const line of all) {
    const listed = BULLET.test(line)
    if (!listed) {
      const head = knownSection(line)
      if (head) {
        section = head
        continue
      }
      if (hasList || INSTALL_LINE.test(line)) continue
    }
    const text = line.replace(BULLET, '').trim()
    if (text) out.push({ section, text })
  }
  return out
}

/** Заметки релиза (`notes` в latest.json) → пункты списка без заголовков разделов (см. `noteItems`). */
export function noteLines(notes: string | undefined | null): string[] {
  return noteItems(notes).map((i) => i.text)
}

/** «только что», «5 мин назад», «3 ч назад», «2 дн назад». */
export function agoText(ts: number, now = Date.now()): string {
  const min = Math.floor((now - ts) / 60_000)
  if (min < 1) return t('только что')
  if (min < 60) return t('{n} мин назад', { n: min })
  const h = Math.floor(min / 60)
  if (h < 24) return t('{n} ч назад', { n: h })
  return t('{n} дн назад', { n: Math.floor(h / 24) })
}

/** «12.4 из 18.0 МБ». */
export function sizeText(got: number, total: number | null): string {
  const mb = (b: number) => (b / 1_048_576).toFixed(1)
  return total ? t('{got} из {total} МБ', { got: mb(got), total: mb(total) }) : t('{n} МБ', { n: mb(got) })
}

/** Причина ошибки обновления из Rust (`update_commands.rs`, канал «Только мне» — `github_dev.rs`): код стоит в начале
 *  текста — `update:<код>: …`, у лимита GitHub ещё минуты до повтора — `update:rate_limited:<минуты>: …`.
 *  `beta_unreachable` ставит само окно: права на бету проверить не удалось; точная причина может быть неизвестна. */
export type UpdateErrorCode =
  | 'mismatch' | 'expired' | 'replaced' | 'network' | 'scope' | 'not_ready'
  | 'offline' | 'github_unavailable' | 'rate_limited' | 'no_builds' | 'verification_failed' | 'timeout' | 'beta_unreachable' | 'reviewed_denied'

const UPDATE_ERROR_CODES: readonly string[] = [
  'mismatch', 'expired', 'replaced', 'network', 'scope', 'not_ready',
  'offline', 'github_unavailable', 'rate_limited', 'no_builds', 'verification_failed', 'timeout', 'beta_unreachable', 'reviewed_denied',
]

/** Через сколько минут повторить после лимита GitHub (`update:rate_limited:<минуты>:`), не меньше минуты. */
export function rateLimitMinutes(error: unknown): number {
  const text = String(error instanceof Error ? error.message : error)
  const minutes = Number(/^update:rate_limited:(\d+):/.exec(text)?.[1])
  return Number.isFinite(minutes) && minutes > 0 ? minutes : 1
}

/** Код причины или `null`, если ошибка пришла без него. По слову «signature» в тексте причину не определяем. */
export function updateErrorCode(error: unknown): UpdateErrorCode | null {
  const text = String(error instanceof Error ? error.message : error)
  const code = /^update:([a-z_]+):/.exec(text)?.[1]
  return code && UPDATE_ERROR_CODES.includes(code) ? (code as UpdateErrorCode) : null
}

/** После ошибки нужна новая проверка (свежее решение), а не повтор загрузки. */
export function needsNewDecision(error: unknown): boolean {
  const code = updateErrorCode(error)
  if (code) return code === 'expired' || code === 'replaced' || code === 'scope' || code === 'not_ready'
  return /expired|scope|revision|not ready|no update|account changed|session changed/i.test(String(error))
}

/** Текст ошибки обновления для карточки. «Подпись не сошлась» — только код `mismatch`. */
export function humanUpdateError(error: unknown): string {
  const s = String(error instanceof Error ? error.message : error)
  switch (updateErrorCode(error)) {
    case 'mismatch': return t('Подпись обновления не сошлась — файл не установлен')
    case 'expired': return t('Решение об обновлении устарело — проверь ещё раз')
    case 'replaced':
    case 'scope':
    case 'not_ready': return t('Обновление отменено или заменено — проверь ещё раз')
    case 'network': return t('Нет связи с сервером обновлений')
    case 'offline': return t('Нет связи с GitHub — проверь интернет')
    case 'github_unavailable': return t('GitHub не отвечает — попробуй позже')
    case 'rate_limited': return t('GitHub ограничил число запросов — повтори через {n} мин', { n: rateLimitMinutes(error) })
    case 'no_builds': return t('На GitHub нет подходящих сборок')
    case 'verification_failed': return t('Сборка не прошла проверку — файл не установлен')
    case 'timeout': return t('GitHub не ответил вовремя')
    case 'reviewed_denied': return t('Бета недоступна для этого аккаунта')
    case 'beta_unreachable': return t('Не удалось проверить доступ к бете. Попробуй позже.')
    default:
  }
  if (/timed? ?out|timeout/i.test(s)) return t('Сервер обновлений не ответил')
  if (/network|connect|dns|error sending request/i.test(s)) return t('Нет связи с сервером обновлений')
  if (/404|not found|release json/i.test(s)) return t('Релиз ещё не опубликован')
  return s ? t(s) : t('Не удалось проверить обновления')
}
