// Закрепы в боковой панели (PC_POLISH 2.2в, app/Rail.svelte): что угодно и в любом стиле панели. Хранятся в настройке
// `tabs.pins` по порядку — ссылка + название и обложка на момент закрепления (у плейлиста сервиса, альбома и
// исполнителя их больше негде взять без сети); свои плейлисты и особые пункты берут свежие данные при показе.
// Чистые функции — тест рядом.
import type { Playlist } from '../lib/api'
import { refKind } from '../lib/services'

/** Сколько свежих своих плейлистов кладём при первом запуске (раньше панель показывала их сама). */
export const RAIL_PINS_MAX = 12
/** Больше закрепов не держим: дальше путь через Медиатеку. */
export const PINS_MAX = 40

/** Свои плейлисты, не скрытые, свежие правки сверху — так панель заполнялась до закрепов. */
export function railPins(playlists: readonly Playlist[], max = RAIL_PINS_MAX): Playlist[] {
  return playlists
    .filter((p) => !p.hidden)
    .slice()
    .sort((a, b) => b.updated_at - a.updated_at)
    .slice(0, max)
}

/** Закреп: `liked` · `downloads` · `wave` · id своего плейлиста (`pl_…`) · ссылка сервиса на плейлист, альбом или
 *  исполнителя (`scpl:…`, `ymal:…`, `scu:…` — по реестру `lib/services`). */
export interface PinItem {
  ref: string
  title: string
  cover: string | null
}

export type PinKind = 'liked' | 'downloads' | 'wave' | 'own' | 'playlist' | 'album' | 'artist'

const SPECIAL: Record<string, PinKind> = { liked: 'liked', downloads: 'downloads', wave: 'wave' }

export function pinKind(ref: string): PinKind | null {
  if (SPECIAL[ref]) return SPECIAL[ref]
  // свой плейлист: на ПК `pl_<26 знаков>`, с iPhone — `pl_<16 hex>`; у ссылок сервисов всегда есть «:»
  if (/^pl_[0-9A-Za-z]+$/.test(ref)) return 'own'
  const kind = refKind(ref)
  return kind === 'playlist' || kind === 'album' || kind === 'artist' ? kind : null
}

/** Список из настройки: битое и неизвестное — вон, повторы — вон, не больше предела. */
export function cleanPins(raw: unknown): PinItem[] {
  if (!Array.isArray(raw)) return []
  const seen = new Set<string>()
  const out: PinItem[] = []
  for (const x of raw) {
    if (!x || typeof x !== 'object') continue
    const { ref, title, cover } = x as Record<string, unknown>
    if (typeof ref !== 'string' || !pinKind(ref) || seen.has(ref)) continue
    seen.add(ref)
    out.push({ ref, title: typeof title === 'string' ? title : '', cover: typeof cover === 'string' && cover ? cover : null })
    if (out.length >= PINS_MAX) break
  }
  return out
}

/** Первый запуск (в настройке ещё ничего): Любимые и свежие свои плейлисты — как панель выглядела раньше. */
export function seedPins(playlists: readonly Playlist[]): PinItem[] {
  return [{ ref: 'liked', title: '', cover: null }, ...railPins(playlists).map(ownPin)]
}

export function ownPin(p: Playlist): PinItem {
  return { ref: p.id, title: p.name, cover: p.covers[0] ?? null }
}

export function isPinned(pins: readonly PinItem[], ref: string): boolean {
  return pins.some((p) => p.ref === ref)
}

/** Закрепить в конец; уже есть — обновить название и обложку на месте; предел — не добавлять. */
export function addPin(pins: readonly PinItem[], item: PinItem): PinItem[] {
  if (!pinKind(item.ref)) return [...pins]
  const at = pins.findIndex((p) => p.ref === item.ref)
  if (at >= 0) return pins.map((p, i) => (i === at ? { ...item } : p))
  if (pins.length >= PINS_MAX) return [...pins]
  return [...pins, { ...item }]
}

export function removePin(pins: readonly PinItem[], ref: string): PinItem[] {
  return pins.filter((p) => p.ref !== ref)
}

export function togglePin(pins: readonly PinItem[], item: PinItem): PinItem[] {
  return isPinned(pins, item.ref) ? removePin(pins, item.ref) : addPin(pins, item)
}

/** Перетащили: с места from на место to (индексы в полном списке). */
export function movePin(pins: readonly PinItem[], from: number, to: number): PinItem[] {
  const out = [...pins]
  if (from < 0 || from >= out.length || from === to) return out
  const [x] = out.splice(from, 1)
  out.splice(Math.max(0, Math.min(out.length, to)), 0, x)
  return out
}

/** Что показать: свои плейлисты — со свежими названием и обложкой, удалённые и скрытые — не показываем
 *  (в настройке остаются: вернётся из скрытых — вернётся и закреп); «Скачанное» — только если что-то скачано. */
export function visiblePins(
  pins: readonly PinItem[],
  ctx: { playlists: readonly Playlist[]; hasDownloads: boolean; offline?: boolean },
): PinItem[] {
  const own = new Map(ctx.playlists.map((p) => [p.id, p]))
  const out: PinItem[] = []
  for (const pin of pins) {
    const kind = pinKind(pin.ref)
    // офлайн: страницы сервисов без сети не открыть — их закрепы прячем (OFFLINE.md: недоступное скрыто)
    if (ctx.offline && (kind === 'playlist' || kind === 'album' || kind === 'artist')) continue
    if (kind === 'own') {
      const p = own.get(pin.ref)
      if (p && !p.hidden) out.push(ownPin(p))
    } else if (kind === 'downloads') {
      if (ctx.hasDownloads) out.push(pin)
    } else if (kind) {
      out.push(pin)
    }
  }
  return out
}

/** Сколько влезает вдоль панели: место / (размер + зазор); не влезли все — последнее место под «⋯». */
export function fitPins(count: number, room: number, size: number, gap: number): { shown: number; more: boolean } {
  const fit = Math.max(0, Math.floor((room + gap) / (size + gap)))
  if (count <= fit) return { shown: count, more: false }
  return { shown: Math.max(0, fit - 1), more: true }
}
