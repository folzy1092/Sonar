// «Микс на двоих» (docs/PACK_2.md §11): 50 треков, которые подойдут мне и другу; меняется раз в сутки.
// Считает клиент: мои Любимые, Любимые и топ исполнителей друга из его профиля, соседи по карте исполнителей.
// Порядок долей: общее у обоих → поочерёдно «его, но в моём вкусе» и «моё, но в его вкусе» → немного соседей →
// добивка остатком. «Никогда» (`wave.artist_prefs`) — мимо, от одного исполнителя — не больше четырёх треков.
// Сид — дата + пара ников по алфавиту: при одинаковых входах у обоих в один день один и тот же порядок.
// **Правила менять в обоих местах** — iPhone `ios/Sonar/Core/Library/DuoMix.swift`, общий пример `duo-mix.fixture.json`.

export const DUO_SIZE = 50
export const NEAR_MAX = 8
export const PER_ARTIST = 4

export interface DuoTrack {
  ref: string
  title: string
  artist: string
  cover_url: string | null
  duration_ms: number
}

export interface DuoInput {
  /** День `YYYY-MM-DD` по местному времени. */
  day: string
  me: string
  friend: string
  mine: readonly DuoTrack[]
  theirs: readonly DuoTrack[]
  theirArtists: readonly string[]
  /** Исполнитель → соседи по карте (имена). */
  near: Readonly<Record<string, readonly string[]>>
  /** Треки соседей из моей медиатеки. */
  extra: readonly DuoTrack[]
  /** Имена с «Никогда». */
  never: readonly string[]
}

/** Ключ имени: буквы и цифры в нижнем регистре (как `artistKey` карты). */
export function duoKey(name: string): string {
  return name.toLowerCase().replace(/[^\p{L}\p{N}]/gu, '')
}

export function duoSeed(day: string, a: string, b: string): string {
  const [x, y] = [a.toLowerCase(), b.toLowerCase()].sort()
  return `${day}|${x}|${y}`
}

/** FNV-1a 32 по UTF-8. */
export function fnv1a(s: string): number {
  let h = 0x811c9dc5
  for (const byte of new TextEncoder().encode(s)) {
    h ^= byte
    h = Math.imul(h, 0x01000193) >>> 0
  }
  return h
}

/** mulberry32: числа в [0, 1). */
export function rng(seed: number): () => number {
  let a = seed >>> 0
  return () => {
    a = (a + 0x6d2b79f5) >>> 0
    let t = a
    t = Math.imul(t ^ (t >>> 15), t | 1) >>> 0
    t = (t ^ (t + Math.imul(t ^ (t >>> 7), t | 61))) >>> 0
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296
  }
}

/** Без повторов ref (первый остаётся), сортировка по ref и тасовка Фишера — Йетса: от порядка входа не зависит. */
export function shuffled<T extends { ref: string }>(list: readonly T[], next: () => number): T[] {
  const seen = new Set<string>()
  const out = list
    .filter((t) => !seen.has(t.ref) && !!seen.add(t.ref))
    .sort((a, b) => (a.ref < b.ref ? -1 : a.ref > b.ref ? 1 : 0))
  for (let i = out.length - 1; i > 0; i--) {
    const j = Math.floor(next() * (i + 1))
    ;[out[i], out[j]] = [out[j], out[i]]
  }
  return out
}

/** Ключи исполнителей и их соседей по карте. */
function taste(names: Iterable<string>, near: DuoInput['near']): Set<string> {
  const byKey = new Map<string, string[]>()
  for (const [n, list] of Object.entries(near)) byKey.set(duoKey(n), [...(byKey.get(duoKey(n)) ?? []), ...list])
  const keys = new Set<string>()
  for (const n of names) {
    const k = duoKey(n)
    if (!k) continue
    keys.add(k)
    for (const m of byKey.get(k) ?? []) {
      const mk = duoKey(m)
      if (mk) keys.add(mk)
    }
  }
  return keys
}

function interleave<T>(a: readonly T[], b: readonly T[]): T[] {
  const out: T[] = []
  for (let i = 0; i < Math.max(a.length, b.length); i++) {
    if (i < a.length) out.push(a[i])
    if (i < b.length) out.push(b[i])
  }
  return out
}

export function duoMix(input: DuoInput, size = DUO_SIZE): DuoTrack[] {
  const never = new Set(input.never.map(duoKey).filter(Boolean))
  const ok = (t: DuoTrack) => !!t.ref && !never.has(duoKey(t.artist))
  const mine = input.mine.filter(ok)
  const theirs = input.theirs.filter(ok)
  const extra = input.extra.filter(ok)

  const theirNames = [...theirs.map((t) => t.artist), ...input.theirArtists]
  const myArt = new Set(mine.map((t) => duoKey(t.artist)))
  const theirArt = new Set(theirNames.map(duoKey).filter(Boolean))
  const myTaste = taste(mine.map((t) => t.artist), input.near)
  const theirTaste = taste(theirNames, input.near)
  const mineRefs = new Set(mine.map((t) => t.ref))
  const theirRefs = new Set(theirs.map((t) => t.ref))

  const both = (t: DuoTrack) => {
    const k = duoKey(t.artist)
    return (mineRefs.has(t.ref) && theirRefs.has(t.ref)) || (myArt.has(k) && theirArt.has(k))
  }
  const inTaste = (set: Set<string>) => (t: DuoTrack) => !both(t) && set.has(duoKey(t.artist))
  const next = rng(fnv1a(duoSeed(input.day, input.me, input.friend)))
  const common = shuffled([...mine, ...theirs].filter(both), next)
  const theirsMine = shuffled(theirs.filter(inTaste(myTaste)), next)
  const mineTheirs = shuffled(mine.filter(inTaste(theirTaste)), next)
  const near = shuffled(extra.filter((t) => myTaste.has(duoKey(t.artist)) || theirTaste.has(duoKey(t.artist))), next)
  const rest = shuffled([...theirs, ...mine, ...extra], next)

  const out: DuoTrack[] = []
  const seen = new Set<string>()
  const perArtist = new Map<string, number>()
  const take = (list: readonly DuoTrack[], limit: number) => {
    let taken = 0
    for (const t of list) {
      if (out.length >= size || taken >= limit) return
      const k = duoKey(t.artist)
      const n = perArtist.get(k) ?? 0
      if (seen.has(t.ref) || n >= PER_ARTIST) continue
      seen.add(t.ref)
      perArtist.set(k, n + 1)
      out.push(t)
      taken++
    }
  }
  take(common, size)
  take(interleave(theirsMine, mineTheirs), size)
  take(near, NEAR_MAX)
  take(rest, size)
  return out
}
