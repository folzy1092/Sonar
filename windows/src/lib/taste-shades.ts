// «Вкус» сам из статистики (docs/TASTE_AUTO.md): оттенки — группы связанных артистов из твоей музыки, уровни на оттенок,
// подсказки «Может, чаще?», круг артистов для новинок. Чистые функции без Svelte; порт на iPhone —
// `ios/Sonar/Core/Library/TasteShades.swift`, **правила менять в обоих местах** (тесты — `taste-shades.test.ts` /
// `TasteShadesTests.swift`, одни и те же примеры).
import { artistKey, withLevel, type ArtistLevel, type ArtistPrefs } from './artist-prefs-core'

/** Артист из статистики за окно (90 дней): ключ — как в `wave.artist_prefs` (`artistKey`). */
export interface TasteArtist {
  key: string
  name: string
  /** Засчитанные прослушивания за 90 дней (совместный трек — каждому соавтору). */
  plays: number
  /** Из них за последние 14 дней. */
  recent: number
  /** Лайкнутых треков артиста. */
  liked: number
  /** Ручных пропусков в первые 30 с за 90 дней (сигнал волны). */
  skips: number
  /** Обложки его треков, самые слушаемые первыми. */
  covers: string[]
}

/** Связь двух артистов (ключи `artistKey`): общие треки, feat., подписки, соседство по карте. */
export interface TasteEdge {
  a: string
  b: string
  w: number
}

/** Уровень оттенка: «Средне» — уровня нет. */
export type ShadeLevel = ArtistLevel | 'mid'
export const SHADE_LEVELS: readonly ShadeLevel[] = ['more', 'mid', 'less', 'never']

export interface Shade {
  /** `shade:<ключ самого слушаемого>` — стабилен, пока главный артист оттенка тот же. */
  id: string
  /** Все артисты оттенка, самые слушаемые первыми. */
  keys: string[]
  /** Имена для заголовка: 2–3 самых слушаемых. */
  names: string[]
  /** «и ещё N». */
  more: number
  /** Доля в процентах, целая. */
  share: number
  plays: number
  /** До 4 обложек без повторов — коллаж 2×2. */
  covers: string[]
  /** Уровень большинства артистов; поровну / разные — null (ни одна кнопка не выбрана). */
  level: ShadeLevel | null
}

export interface TasteView {
  shades: Shade[]
  /** Хвост «Остальное»: оттенки < 1 % и всё, что не влезло в 12. */
  rest: { share: number; count: number } | null
  /** Всего прослушиваний за окно (по артистам). */
  total: number
}

export const MAX_SHADES = 12
export const MIN_SHARE = 0.01
/** Меньше прослушиваний — пустое состояние «Послушай немного». */
export const MIN_PLAYS = 10
const LABEL_ROUNDS = 10
const EPS = 1e-9

/** Порядок артистов: прослушивания, лайки, ключ — одинаково на ПК и iPhone. */
function byWeight(a: TasteArtist, b: TasteArtist): number {
  return b.plays - a.plays || b.liked - a.liked || (a.key < b.key ? -1 : a.key > b.key ? 1 : 0)
}

/** Ключ узла карты исполнителей — как Rust `artist_graph::parse::key`: буквы и цифры в нижнем регистре, а у имени из
 *  одних знаков («$$$») — само имя в нижнем регистре. */
export function graphKey(name: string): string {
  const k = [...name.toLowerCase()].filter((c) => /[\p{L}\p{N}]/u.test(c)).join('')
  return k || name.trim().toLowerCase()
}

/** Рёбра карты (ключи узлов) → рёбра по ключам вкуса для тех, кто есть в `artists`. */
export function mapEdges(artists: readonly TasteArtist[], edges: readonly TasteEdge[]): TasteEdge[] {
  const byGraph = new Map<string, string>()
  for (const a of artists) {
    const g = graphKey(a.name)
    if (g && !byGraph.has(g)) byGraph.set(g, a.key)
  }
  const out: TasteEdge[] = []
  for (const e of edges) {
    const a = byGraph.get(e.a)
    const b = byGraph.get(e.b)
    if (a && b && a !== b && e.w > 0) out.push({ a, b, w: e.w })
  }
  return out
}

/** Группы артистов: распространение меток по связям (как кучки карты, `artist-map/layout.ts` `clusters`); артист без
 *  связей — свой оттенок. Сначала самые слушаемые. */
export function groupArtists(artists: readonly TasteArtist[], edges: readonly TasteEdge[]): string[][] {
  const order = [...artists].sort(byWeight)
  const label = new Map(order.map((a, i) => [a.key, i]))
  const adj = new Map<string, Map<string, number>>()
  for (const e of edges) {
    if (e.a === e.b || !label.has(e.a) || !label.has(e.b) || !(e.w > 0)) continue
    for (const [x, y] of [
      [e.a, e.b],
      [e.b, e.a],
    ]) {
      const m = adj.get(x) ?? new Map<string, number>()
      m.set(y, (m.get(y) ?? 0) + e.w)
      adj.set(x, m)
    }
  }
  for (let round = 0; round < LABEL_ROUNDS; round++) {
    let moved = false
    for (const a of order) {
      const nb = adj.get(a.key)
      if (!nb?.size) continue
      const score = new Map<number, number>()
      for (const [k, w] of nb) {
        const l = label.get(k)!
        score.set(l, (score.get(l) ?? 0) + w)
      }
      let best = label.get(a.key)!
      let bestScore = score.get(best) ?? 0
      for (const [l, s] of score) {
        if (s > bestScore + EPS || (Math.abs(s - bestScore) <= EPS && l < best)) {
          best = l
          bestScore = s
        }
      }
      if (best !== label.get(a.key)) {
        label.set(a.key, best)
        moved = true
      }
    }
    if (!moved) break
  }
  const groups = new Map<number, string[]>()
  order.forEach((a, i) => {
    // без связей — своя группа (отрицательная метка не совпадёт ни с чьей)
    const l = adj.get(a.key)?.size ? label.get(a.key)! : -1 - i
    groups.set(l, [...(groups.get(l) ?? []), a.key])
  })
  return [...groups.values()]
}

/** Коллаж: первая обложка каждого артиста, потом вторые… — до 4, без повторов. */
export function shadeCovers(members: readonly TasteArtist[], max = 4): string[] {
  const out: string[] = []
  const depth = Math.max(0, ...members.map((m) => m.covers.length))
  for (let i = 0; i < depth && out.length < max; i++) {
    for (const m of members) {
      const c = m.covers[i]
      if (c && !out.includes(c)) out.push(c)
      if (out.length >= max) break
    }
  }
  return out
}

/** Уровень оттенка — у строгого большинства артистов («Средне» — без уровня); иначе null. */
export function shadeLevel(keys: readonly string[], prefs: ArtistPrefs): ShadeLevel | null {
  if (!keys.length) return null
  const count = new Map<ShadeLevel, number>()
  for (const k of keys) {
    const l = prefs?.[k]?.level
    const level: ShadeLevel = l === 'more' || l === 'less' || l === 'never' ? l : 'mid'
    count.set(level, (count.get(level) ?? 0) + 1)
  }
  for (const [l, n] of count) if (n * 2 > keys.length) return l
  return null
}

/** Оттенки из статистики: группы, доли, хвост, имена, обложки, уровень. Артисты без прослушиваний и лайков не входят. */
export function tasteShades(artists: readonly TasteArtist[], edges: readonly TasteEdge[], prefs: ArtistPrefs): TasteView {
  const pool = artists.filter((a) => a.key && (a.plays > 0 || a.liked > 0))
  const byKey = new Map(pool.map((a) => [a.key, a]))
  const total = pool.reduce((s, a) => s + a.plays, 0)
  if (total <= 0) return { shades: [], rest: null, total: 0 }
  const groups = groupArtists(pool, edges).map((keys) => {
    const members = keys.map((k) => byKey.get(k)!).sort(byWeight)
    return { members, plays: members.reduce((s, m) => s + m.plays, 0) }
  })
  groups.sort((a, b) => b.plays - a.plays || (a.members[0].key < b.members[0].key ? -1 : 1))
  const shades: Shade[] = []
  let restPlays = 0
  let restCount = 0
  for (const g of groups) {
    if (shades.length >= MAX_SHADES || g.plays / total < MIN_SHARE) {
      restPlays += g.plays
      restCount += g.members.length
      continue
    }
    const keys = g.members.map((m) => m.key)
    const named = g.members.length <= 3 ? g.members.length : 2
    shades.push({
      id: `shade:${keys[0]}`,
      keys,
      names: g.members.slice(0, named).map((m) => m.name),
      more: g.members.length - named,
      share: Math.round((100 * g.plays) / total),
      plays: g.plays,
      covers: shadeCovers(g.members),
      level: shadeLevel(keys, prefs),
    })
  }
  const rest = restCount ? { share: Math.round((100 * restPlays) / total), count: restCount } : null
  return { shades, rest, total }
}

/** Уровень всем артистам оттенка (формат `wave.artist_prefs` прежний — синк и Rust работают как есть). */
export function withShadeLevel(prefs: ArtistPrefs, members: readonly { name: string }[], level: ShadeLevel): ArtistPrefs {
  let next = prefs
  for (const m of members) next = withLevel(next, m.name, level === 'mid' ? null : level)
  return next
}

// ——— подсказки «Может, чаще?» (§2.3) ———

export type HintKind = 'listening' | 'around' | 'skips'
export interface TasteHint {
  /** `<вид>:<ключ>` — по нему крестик прячет подсказку на 30 дней. */
  id: string
  kind: HintKind
  key: string
  name: string
  /** Для «Из окружения {artist}» — чьё окружение. */
  from?: string
  /** Что делает единственная кнопка. */
  level: 'more' | 'less'
}

export const HINTS_MAX = 3
export const HINT_HIDE_MS = 30 * 86_400_000
/** «Слушаешь {artist}»: столько прослушиваний за 2 недели. */
export const HINT_RECENT = 3
/** «Реже?»: ранних пропусков не меньше и не меньше, чем прослушиваний. */
export const HINT_SKIPS = 3

/** Кандидат «Из окружения»: сосед по карте самого большого оттенка. */
export interface AroundCandidate {
  name: string
  from: string
}

export function tasteHints(
  artists: readonly TasteArtist[],
  prefs: ArtistPrefs,
  around: readonly AroundCandidate[],
  hidden: Readonly<Record<string, number>>,
  now: number,
): TasteHint[] {
  const shown = (id: string) => !(now - (hidden?.[id] ?? -Infinity) < HINT_HIDE_MS)
  const free = (key: string) => !prefs?.[key]
  const byKey = new Map(artists.map((a) => [a.key, a]))
  const listening = artists
    .filter((a) => a.recent >= HINT_RECENT && free(a.key))
    .sort((a, b) => b.recent - a.recent || byWeight(a, b))
    .map((a): TasteHint => ({ id: `listening:${a.key}`, kind: 'listening', key: a.key, name: a.name, level: 'more' }))
  const near = around
    .map((c) => ({ ...c, key: artistKey(c.name) }))
    .filter((c) => c.key && free(c.key) && (byKey.get(c.key)?.plays ?? 0) <= 1)
    .map((c): TasteHint => ({ id: `around:${c.key}`, kind: 'around', key: c.key, name: c.name, from: c.from, level: 'more' }))
  const skips = artists
    .filter((a) => a.skips >= HINT_SKIPS && a.skips >= a.plays && prefs?.[a.key]?.level !== 'less' && prefs?.[a.key]?.level !== 'never')
    .sort((a, b) => b.skips - a.skips || byWeight(a, b))
    .map((a): TasteHint => ({ id: `skips:${a.key}`, kind: 'skips', key: a.key, name: a.name, level: 'less' }))
  // по очереди из каждого вида, чтобы три карточки не были об одном
  const lists = [listening, near, skips].map((l) => l.filter((h) => shown(h.id)))
  const out: TasteHint[] = []
  const seen = new Set<string>()
  for (let i = 0; out.length < HINTS_MAX && lists.some((l) => i < l.length); i++) {
    for (const l of lists) {
      const h = l[i]
      if (h && !seen.has(h.key) && out.length < HINTS_MAX) {
        seen.add(h.key)
        out.push(h)
      }
    }
  }
  return out
}

/** Скрыть подсказку на 30 дней; старые отметки (старше 30 дней) выкидываются. */
export function hideHint(hidden: Readonly<Record<string, number>>, id: string, now: number): Record<string, number> {
  const out: Record<string, number> = {}
  for (const [k, at] of Object.entries(hidden ?? {})) if (now - at < HINT_HIDE_MS) out[k] = at
  out[id] = now
  return out
}

// ——— новинки (§2.5) ———

/** Доля оттенка, с которой его артистов зовёт колокольчик новинок. */
export const RELEASE_MIN_SHARE = 2

/** Чьи новинки показывать: подписки + артисты оттенков с долей ≥ 2 % + «Чаще»; «Реже» и «Никогда» — никогда. */
export function releaseArtistKeys(view: TasteView, prefs: ArtistPrefs, follows: readonly string[]): Set<string> {
  const out = new Set<string>()
  for (const f of follows) out.add(artistKey(f))
  for (const s of view.shades) if (s.share >= RELEASE_MIN_SHARE) for (const k of s.keys) out.add(k)
  for (const [k, p] of Object.entries(prefs ?? {})) if (p?.level === 'more') out.add(k)
  for (const [k, p] of Object.entries(prefs ?? {})) if (p?.level === 'less' || p?.level === 'never') out.delete(k)
  out.delete('')
  return out
}
