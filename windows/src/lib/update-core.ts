// Чистая логика автообновления (ROADMAP W6): сравнение версий Г.О.Ф, разбор `updates/changelog.json`
// и заметок релиза. Без Tauri — покрыто тестами. Подписи — на языке интерфейса (lib/i18n.svelte.ts).
import { t } from './i18n.svelte'

/** Запись `updates/changelog.json`. `platform` нет — запись общая для всех клиентов. */
export interface ChangelogEntry {
  version: string
  date: string
  platform?: 'windows' | 'ios'
  title?: string
  changes: string[]
  /** Те же пункты по разделам, если источник их различает (`new` / `fixed` в changelog.json, тип коммита у авто-патча). */
  sections?: ChangeSection[]
}

/** Версия без номера сборки CI: «0.5.0+12» → «0.5.0» (записи changelog.json ведутся по `X.Y.Z`). */
export const stripBuild = (version: string): string => version.replace(/\+.*$/, '')

/** Номер сборки CI из версии: «0.5.0+12» → 12; нет «+N» — `null`. */
export function buildOf(version: string): number | null {
  const m = /\+(\d+)$/.exec(version)
  return m ? Number.parseInt(m[1], 10) : null
}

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

/** Записи для Windows (и общие), новые сверху, без мусора. Кроме плоского `changes` читает `new` и `fixed` —
 *  как у iPhone (UpdateManifest.swift): такие пункты попадают в «Добавлено» и «Исправлено», а не в «Изменено». */
export function parseChangelog(raw: unknown): ChangelogEntry[] {
  if (!Array.isArray(raw)) return []
  const list: ChangelogEntry[] = []
  for (const r of raw) {
    if (!r || typeof r !== 'object') continue
    const e = r as ChangelogEntry & { new?: unknown; fixed?: unknown }
    if (typeof e.version !== 'string' || (e.platform && e.platform !== 'windows')) continue
    const added = strings(e.new)
    const fixed = strings(e.fixed)
    if (!Array.isArray(e.changes) && !added.length && !fixed.length) continue
    const plain = strings(e.changes)
    list.push({
      version: e.version,
      ...(e.platform ? { platform: e.platform } : {}),
      ...(typeof e.title === 'string' ? { title: e.title } : {}),
      date: typeof e.date === 'string' ? e.date : '',
      changes: [...added, ...plain, ...fixed],
      ...(added.length || fixed.length
        ? {
            sections: [
              { name: 'added', items: added },
              { name: 'changes', items: plain },
              { name: 'fixed', items: fixed },
            ],
          }
        : {}),
    })
  }
  return list.sort((a, b) => compareVersions(b.version, a.version))
}

/** Ответ сервера `GET /api/updates/windows/history` (API.md §8) → записи истории, новые сверху. `sections` сервера
 *  (`added` / `changed` / `fixed`) идут в разделы как есть; нет их (список коммитов CI) — раздел по типу коммита из `notes`,
 *  как у релизов GitHub. Ответ не тот или записей нет — `null`: вызывающий идёт к запасному источнику. */
export function parseServerHistory(raw: unknown): ChangelogEntry[] | null {
  const items = raw && typeof raw === 'object' ? (raw as { items?: unknown }).items : null
  if (!Array.isArray(items)) return null
  const list: ChangelogEntry[] = []
  for (const r of items) {
    if (!r || typeof r !== 'object') continue
    const e = r as { version?: unknown; published_at?: unknown; notes?: unknown; sections?: unknown }
    if (typeof e.version !== 'string' || !e.version) continue
    const given = e.sections && typeof e.sections === 'object' ? (e.sections as Record<string, unknown>) : {}
    let sections: ChangeSection[] = (['added', 'changed', 'fixed'] as const).map((name) => ({ name, items: strings(given[name]) }))
    if (!sections.some((s) => s.items.length)) {
      const found = releaseChanges(typeof e.notes === 'string' ? e.notes : '')
      sections = (['added', 'changed', 'fixed'] as const).map((kind) => ({ name: kind, items: found.filter((i) => i.kind === kind).map((i) => i.text) }))
    }
    if (!sections.some((s) => s.items.length)) continue
    const ms = typeof e.published_at === 'number' && Number.isFinite(e.published_at) ? e.published_at : null
    list.push({
      version: e.version,
      date: ms === null ? '' : new Date(ms).toISOString().slice(0, 10),
      platform: 'windows',
      changes: sections.flatMap((s) => s.items),
      sections,
    })
  }
  return list.length ? list.sort((a, b) => compareVersions(b.version, a.version)) : null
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

export type ChangeKind = 'added' | 'changed' | 'fixed'

/** Объединённый раздел «Что нового». */
export interface MergedChanges {
  kind: ChangeKind
  items: string[]
}

// Названия разделов из changelog.json, GitHub-релизов и ответов сервера → три раздела экрана. Всё незнакомое — «Изменено».
// Менять в обоих местах: ios/Sonar/Update/UpdateManifest.swift (WhatsNew), общий пример — update-changes.fixture.json.
const ADDED_NAMES = new Set(['добавлено', 'добавлен', 'новое', 'новые функции', 'новинки', 'added', 'new', 'feature', 'features', 'feat'])
const FIXED_NAMES = new Set(['исправлено', 'исправления', 'исправление', 'исправлены', 'фиксы', 'фикс', 'баги', 'fixed', 'fixes', 'fix', 'bugfix', 'bugfixes'])

export function sectionKind(name: string): ChangeKind {
  const key = name.trim().replace(/[:.]+$/, '').toLowerCase()
  if (ADDED_NAMES.has(key)) return 'added'
  if (FIXED_NAMES.has(key)) return 'fixed'
  return 'changed'
}

const sameItem = (s: string) => s.trim().replace(/\s+/g, ' ').toLowerCase()

/** «Что нового» накопительно: все версии строго новее `installed` и не новее `target` (нет границы — не режем),
 *  пункты по разделам Добавлено → Изменено → Исправлено, от новой версии к старой, одинаковые пункты (без учёта
 *  регистра и лишних пробелов) — один раз, пустые разделы не возвращаются. `entries` — от новой версии к старой. */
export function mergeChanges(entries: ReleaseChanges[], installed?: string | null, target?: string | null): MergedChanges[] {
  const buckets: Record<ChangeKind, string[]> = { added: [], changed: [], fixed: [] }
  const seen: Record<ChangeKind, Set<string>> = { added: new Set(), changed: new Set(), fixed: new Set() }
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
  return (['added', 'changed', 'fixed'] as const).filter((kind) => buckets[kind].length).map((kind) => ({ kind, items: buckets[kind] }))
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

/** История версий: записи `changelog.json` (с названиями) + каждый выпущенный релиз `windows-v*`
 *  (авто-патчи с CI в changelog не попадают — их пункты берутся из заметок релиза). Новые сверху. */
export function mergeReleases(log: ChangelogEntry[], releases: GhRelease[]): ChangelogEntry[] {
  const have = new Set(log.map((e) => e.version))
  const extra: ChangelogEntry[] = []
  for (const r of releases) {
    // тег CI — `windows-v0.5.363`; старые — `windows-v0.5.0+12`: у них номер сборки отбрасывается, сборки одной версии — одна запись
    const m = /^windows-v(\d+\.\d+\.\d+[\w.-]*)(?:\+\d+)?$/.exec(r.tag_name ?? '')
    if (!m || r.draft || have.has(m[1])) continue
    have.add(m[1])
    // авто-патч: заметки — сообщения коммитов; служебные (объявления сборок, доки) — мимо
    const items = releaseChanges(r.body).slice(0, 14)
    extra.push({
      version: m[1],
      date: (r.published_at ?? '').slice(0, 10),
      platform: 'windows',
      changes: items.map((i) => i.text),
      sections: (['added', 'changed', 'fixed'] as const).map((kind) => ({ name: kind, items: items.filter((i) => i.kind === kind).map((i) => i.text) })),
    })
  }
  return [...log, ...extra].sort((a, b) => compareVersions(b.version, a.version))
}

/** Служебный коммит, а не изменение для людей: объявления сборок iOS, `[skip ci]`, слияния, доки и чистка. */
const SERVICE = /^(?:updates|docs|chore|ci|build|test|style|merge)\b|\[skip ci\]|^Merge /i
/** Тип коммита в начале строки: `feat: `, `fix(ios): `, `refactor!: `. */
const KIND = /^(?:feat|fix|perf|refactor|revert)(?:\([^)]*\))?!?:\s*/i

/** Строка заметок → пункт истории версий: служебное — `null`, у остального снят тип коммита и первая буква
 *  заглавная («fix: сведение — …» → «Сведение — …»). */
export function cleanChange(line: string): string | null {
  const text = line.trim()
  if (!text || SERVICE.test(text)) return null
  const bare = text.replace(KIND, '')
  return bare ? bare.charAt(0).toUpperCase() + bare.slice(1) : null
}

/** Заметки релиза → пункты с разделом по типу коммита: `feat` — добавлено, `fix` — исправлено, остальное — изменено. */
export function releaseChanges(notes: string | undefined | null): { kind: ChangeKind; text: string }[] {
  return noteLines(notes).flatMap((line) => {
    const text = cleanChange(line)
    if (text === null) return []
    const kind: ChangeKind = /^feat(?:\([^)]*\))?!?:/i.test(line) ? 'added' : /^fix(?:\([^)]*\))?!?:/i.test(line) ? 'fixed' : 'changed'
    return [{ kind, text }]
  })
}

/** Заметки релиза → пункты для людей (история версий и «Что нового»): без служебных коммитов. */
export function releaseNotes(notes: string | undefined | null): string[] {
  return noteLines(notes).map(cleanChange).filter((c): c is string => c !== null)
}

/** Заметки релиза (`notes` в latest.json) → пункты списка: строки «- …», «• …» или просто строки. */
export function noteLines(notes: string | undefined | null): string[] {
  if (!notes) return []
  return notes
    .split(/\r?\n/)
    .map((l) => l.replace(/^\s*(?:[-*•]|\d+[.)])\s*/, '').trim())
    .filter(Boolean)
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
