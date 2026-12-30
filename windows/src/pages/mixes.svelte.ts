// Подборки «Для тебя» (Главная → карточка → MixPage): «Твой вечер/утро/день/ночь» и «Недавнее» — из
// локальной истории (`home`), «Новое для тебя», «Свежие артисты» и «Похоже на трек» — из похожего на
// любимое (сеть), их держим до полуночи в localStorage, чтобы Главная не ходила в сеть при каждом
// открытии. Отбор и кэш — чистый `lib/home-mixes.ts`.
import { api, type Artist, type Track } from '../lib/api'
import { settings } from '../lib/settings.svelte'
import { t } from '../lib/i18n.svelte'
import { byId, isLocalRef } from '../lib/services'
import { relatedLookup } from '../lib/artist-map/api'
import {
  baselineCapsuleDiscoveries,
  capsuleDiscoveries,
  cleanPool,
  cleanSimilar,
  curatedMix,
  dayKey,
  dedupe,
  isFresh,
  MIX_LIMIT,
  mixSeeds,
  parseSeed,
  pickWithReasons,
  preferDifferentPreview,
  readCache,
  toSeed,
  trackArtists,
  type MixCache,
  type MixReason,
  type MixId,
  type SeedTrack,
} from '../lib/home-mixes'
import { DAYPART_TEXT, daypart, home, confirmedHomeOwner } from './home-data.svelte'
import { captureLibraryScope, onLibraryScopeChange } from '../lib/library-scope'
import { dailyCapsuleWithReserve, CAPSULE_SIZE, CAPSULE_STALE_WINDOW, type CapsuleSlot } from '../lib/daily-capsule'
import { wave } from '../player/my-wave.svelte'
import { artistTaste } from '../lib/artist-prefs.svelte'
import { prefList } from '../lib/artist-prefs-core'
import { TEMPLATES } from '../lib/smart'

// У прежнего ключа v3 нет владельца. Не читаем его даже при первом входе.
async function cacheKey(owner: string): Promise<string | null> {
  try {
    const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(owner))
    return 'sonar.home-mixes.v4.' + Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('')
  } catch {
    return null
  }
}
const preferredSource = () => byId(settings.get('general.platform'))?.id
/** Сколько затравок (любимых треков) спрашиваем о похожем. */
const SEEDS = 8
/** Сколько похожих берём на одну затравку. */
const PER_SEED = 40
/** Сколько истории смотрим, чтобы понять, каких исполнителей пользователь уже знает. */
const KNOWN_HISTORY = 500
/** В «Твоём вечере» и «Похоже на трек» одного исполнителя может быть больше, чем в «Новом». */
const MAX_PER_ARTIST_LOOSE = 3

function storageGet(key: string): string | null {
  try {
    return localStorage.getItem(key)
  } catch {
    return null
  }
}

function storageSet(key: string, c: MixCache) {
  try {
    localStorage.setItem(key, JSON.stringify(c))
  } catch {
    // нет хранилища (приватный режим, квота) — подборки просто соберутся заново
  }
}

const eligibleMix = (t: Track) => t.available !== false && !wave.isDisliked(t.ref) && !artistTaste.isNever(t)

/** Любимые, которые давно не играли (как шаблон умного плейлиста «Давно не слушал», но окно — месяц). */
const CAPSULE_STALE_DAYS = 30

async function staleLiked(): Promise<Track[]> {
  const forgotten = TEMPLATES.find((x) => x.id === 'forgotten')!.rules
  const rules = { ...forgotten, conditions: [{ field: 'last_played' as const, op: 'before' as const, days: CAPSULE_STALE_DAYS }], limit: CAPSULE_STALE_WINDOW }
  return (await api.smartPreview(rules)).tracks
}

/** Что пользователь уже знает и что любит: исполнители истории и Любимых, затравки для похожего. */
async function gatherTaste() {
  const [recent, favs, liked, stats] = await Promise.all([
    api.recentTracks(KNOWN_HISTORY).catch(() => [] as Track[]),
    api.favorites().catch(() => [] as Track[]),
    api.likedCatalog<Artist>('artist').catch(() => [] as Artist[]),
    api.stats('month').catch(() => null),
  ])
  const statArtists = [stats?.top_artist?.name, ...(stats?.more_artists ?? []).map((a) => a.name)].filter((n): n is string => !!n)
  const known = [...recent, ...favs].flatMap((x) => trackArtists(x).map((a) => a.name)).concat(liked.map((a) => a.name), statArtists)
  const seedsFromMedia = mixSeeds([...favs.slice(0, 30), ...recent.slice(0, 30)].filter(x => !isLocalRef(x.ref)), preferredSource(), SEEDS)
  // Keep the most-played anchors, then distinct artists and both catalogs if available.
  const head = (stats?.top_tracks ?? []).slice(0, 2).map(x => x.ref).filter(ref => !isLocalRef(ref))
  const seeds = [...new Set([...head, ...seedsFromMedia.map(x => x.ref)])].slice(0, SEEDS)
  // подпись затравки для «почему этот трек» — её исполнитель
  const artistOf = new Map<string, string>()
  for (const x of [...(stats?.top_tracks ?? []), ...favs, ...recent]) if (x.artist && !artistOf.has(x.ref)) artistOf.set(x.ref, x.artist)
  return { known, taste: statArtists, seeds, seedLabel: (ref: string) => artistOf.get(ref) ?? '' }
}

class Mixes {
  newTracks = $state<Track[]>([])
  fresh = $state<Track[]>([])
  private capsuleReserve = $state<Track[]>([])
  like = $state<Track[]>([])
  /** Почему трек в «Новом» и «Свежих» (ref → причина). */
  reasons = $state<Record<string, MixReason>>({})
  loading = $state(false)
  likeLoading = $state(false)
  /** «Капсула дня»: треки и причина выбора каждого (ref → доля). */
  capsule = $state<Track[]>([])
  capsuleSlots = $state<Record<string, CapsuleSlot>>({})
  capsuleLoading = $state(false)
  private capsuleDay = ''
  /** Для какой затравки собрано `like` (ref). */
  private likeFor = $state<string | null>(null)
  private day = ''
  private memory: MixCache | null = null
  private write = 0
  private read = 0

  constructor() {
    onLibraryScopeChange(changed => {
      this.read++
      this.write++
      this.loading = this.likeLoading = this.capsuleLoading = false
      if (!changed && confirmedHomeOwner()) return
      this.memory = null
      this.day = this.capsuleDay = ''
      this.likeFor = null
      this.newTracks = []
      this.fresh = []
      this.capsuleReserve = []
      this.like = []
      this.capsule = []
      this.reasons = {}
      this.capsuleSlots = {}
    })
  }

  /** Затравка «Похоже на трек»: выбранная в настройке, иначе — последний прослушанный трек. */
  get seed(): SeedTrack | null {
    const chosen = parseSeed(settings.get('home.similar_seed'))
    if (chosen) return chosen
    const last = home.recent.find((x) => !isLocalRef(x.ref))
    return last ? toSeed(last) : null
  }

  get chosenSeed(): boolean {
    return parseSeed(settings.get('home.similar_seed')) !== null
  }

  /** Подборка целиком (страница и карточка). */
  tracks(id: MixId): Track[] {
    switch (id) {
      case 'capsule':
        return this.capsule
      case 'daypart':
        return curatedMix(home.mix.filter(eligibleMix), preferredSource(), MAX_PER_ARTIST_LOOSE)
      case 'recent':
        return dedupe(home.recent.filter(x => x.available !== false)).slice(0, MIX_LIMIT)
      case 'new':
        return this.newTracks
      case 'fresh':
        // Both discovery shelves are built from the same pools. Fresh contains only the strong tier.
        return preferDifferentPreview(this.fresh, this.newTracks)
      case 'like':
        return this.likeFor === this.seed?.ref ? this.like : []
    }
  }

  /** Название подборки (уже переведённое). */
  title(id: MixId): string {
    switch (id) {
      case 'capsule':
        return t('Капсула дня')
      case 'daypart':
        return t(DAYPART_TEXT[daypart(new Date().getHours())].mix)
      case 'recent':
        return t('Недавнее')
      case 'new':
        return t('Новое для тебя')
      case 'fresh':
        return t('Свежие артисты')
      case 'like': {
        const s = this.seed
        return s ? t('Похоже на «{title}»', { title: s.title }) : t('Похоже на трек')
      }
    }
  }

  /** Строка под названием: откуда треки. */
  about(id: MixId): string {
    switch (id) {
      case 'capsule':
        return t('До 15 треков на сегодня: давние любимые, открытия и случайные треки из медиатеки. Завтра — новые')
      case 'daypart':
        return t('Что ты слушаешь в эти часы и твои лайки')
      case 'recent':
        return t('Последнее, что ты слушал')
      case 'new':
        return t('Исполнители в твоём вкусе, которых ты ещё не слушал')
      case 'fresh':
        return t('Малоизвестные исполнители рядом с твоим вкусом — по счётчику прослушиваний SoundCloud')
      case 'like': {
        const s = this.seed
        return s ? t('Похожее на «{title}» — {artist}', { title: s.title, artist: s.artist }) : t('Выбери трек, соберу похожее')
      }
    }
  }

  /** Почему трек в подборке — строка под ним; только «Новое» и «Свежие», у остальных причина в шапке. */
  why(id: MixId, ref: string): string {
    if (id === 'capsule') return this.capsuleWhy(ref)
    if (id !== 'new' && id !== 'fresh') return ''
    const r = this.reasons[ref]
    if (!r) return ''
    const parts: string[] = []
    if (r.seeds.length) parts.push(t('Похоже на {list}', { list: r.seeds.slice(0, 3).join(', ') }))
    if (r.near) parts.push(t('Рядом с {artist} на карте исполнителей', { artist: r.near }))
    return parts.join(' · ')
  }

  private capsuleWhy(ref: string): string {
    switch (this.capsuleSlots[ref]) {
      case 'stale':
        return t('Из Любимых — давно не играл')
      case 'near': {
        const near = this.reasons[ref]?.near
        return near ? t('Рядом с {artist} на карте исполнителей', { artist: near }) : t('Новое рядом с твоим вкусом')
      }
      case 'random':
        return t('Случайный из твоей медиатеки')
      default:
        return ''
    }
  }

  isLoading(id: MixId): boolean {
    if (id === 'capsule') return this.capsuleLoading || (this.loading && !this.capsule.length)
    if (id === 'daypart' || id === 'recent') return home.loading
    if (id === 'like') return this.likeLoading
    return this.loading
  }

  /** Подборки из сети: сегодняшний кэш — сразу, нет его — собираем; `force` — собрать заново. */
  async load(force = false) {
    const scope = captureLibraryScope()
    const read = ++this.read
    const current = () => scope() && read === this.read
    let cache = !force && this.memory?.day === dayKey() ? this.memory : null
    const owner = confirmedHomeOwner()
    if (!force && !cache && owner) {
      const key = await cacheKey(owner)
      if (!current() || confirmedHomeOwner() !== owner) return
      if (key) cache = readCache(storageGet(key))
    }
    if (cache) {
      this.memory = cache
      this.day = cache.day
      this.newTracks = cache.new
      this.fresh = cache.fresh
      this.capsuleReserve = cache.capsuleReserve ?? []
      this.reasons = cache.why
      if (cache.seed) {
        this.like = cache.like
        this.likeFor = cache.seed
      }
    }
    if (!cache || !cache.new.length) await this.loadDiscover(owner)
    if (!current()) return
    await this.loadCapsule(force)
    if (current()) await this.loadLike(force, owner)
  }

  /** Капсула меняется в полночь: тот же день — не пересобираем (сид — дата, итог тот же). */
  private async loadCapsule(force: boolean) {
    const day = dayKey()
    const eligible = (t: Track) => t.available !== false && !wave.isDisliked(t.ref) && !artistTaste.isNever(t)
    if (this.capsuleLoading || (!force && this.capsuleDay === day && this.capsule.length === CAPSULE_SIZE && this.capsule.every(eligible))) return
    const current = captureLibraryScope()
    this.capsuleLoading = true
    try {
      const [stale, favs] = await Promise.all([staleLiked().catch(() => [] as Track[]), api.favorites().catch(() => [] as Track[])])
      if (!current()) return
      // «соседи по карте» — новые треки, чей исполнитель рядом с любимыми; таких нет — просто новое для тебя
      const discoveries = this.newTracks.filter(eligible)
      const near = baselineCapsuleDiscoveries(discoveries, this.reasons)
      const reserve = capsuleDiscoveries(discoveries, this.capsuleReserve.filter(eligible),
        [...this.newTracks, ...this.fresh], this.reasons)
      const pool = [...favs, ...home.recent].filter(eligible)
      const never = prefList(artistTaste.prefs).filter((p) => p.level === 'never').map((p) => p.name)
      const byRef = new Map([...stale, ...near, ...reserve, ...pool].map((x) => [x.ref, x]))
      const items = dailyCapsuleWithReserve({ day, stale: stale.filter(eligible), near, pool, never }, reserve)
      this.capsule = items.map((x) => byRef.get(x.track.ref)!).filter(Boolean)
      this.capsuleSlots = Object.fromEntries(items.map((x) => [x.track.ref, x.slot]))
      this.capsuleDay = day
    } finally {
      if (current()) this.capsuleLoading = false
    }
  }

  private async loadDiscover(owner: string | null) {
    if (this.loading) return
    const current = captureLibraryScope()
    this.loading = true
    try {
      const { known, taste, seeds, seedLabel } = await gatherTaste()
      if (!current()) return
      const [results, related] = await Promise.all([
        Promise.allSettled(seeds.map((ref) => api.similarTracks(ref, PER_SEED))),
        // соседи любимых по карте исполнителей — доп. сигнал: их треки выше
        relatedLookup(taste),
      ])
      if (!current()) return
      // хвост выдачи (перезаливы, треки на десяток прослушиваний) — не вкус, чистим до отбора
      const ok = seeds.flatMap((ref, i) => (results[i].status === 'fulfilled' ? [{ ref, pool: cleanPool((results[i] as PromiseFulfilledResult<Track[]>).value) }] : []))
      const pools = ok.map((x) => x.pool)
      const seedLabels = ok.map((x) => seedLabel(x.ref))
      const exclude = new Set(seeds)
      const base = { known, taste, related, exclude, seedLabels, preferSource: preferredSource() }
      const picked = pickWithReasons(pools, { ...base, filter: eligibleMix, fillToLimit: true, maxPerArtist: MAX_PER_ARTIST_LOOSE })
      // «Свежие» — только надёжные (советуют ≥ 2 затравки или сосед любимых): мало — значит мало, без добора
      const newTracks = picked.map(p => p.track)
      const fresh = pickWithReasons(pools, { ...base, filter: (x) => eligibleMix(x) && isFresh(x), fill: false, avoidOverlap: newTracks })
      const freshTracks = fresh.map(p => p.track)
      // Same resolved pools, not another provider request. Reserve only strong discovery candidates.
      const reserve = pickWithReasons(pools, { ...base, filter: eligibleMix, fill: false, avoidOverlap: [...newTracks, ...freshTracks] })
      this.newTracks = newTracks
      this.fresh = freshTracks
      this.capsuleReserve = reserve.map(p => p.track)
      this.reasons = Object.fromEntries([...picked, ...fresh, ...reserve].map((p) => [p.track.ref, p.why]))
      this.day = dayKey()
      await this.save(owner)
    } catch {
      // нет сети или сервисов — карточки покажут подсказку
    } finally {
      if (current()) this.loading = false
    }
  }

  /** «Похоже на трек»: тот же трек сегодня — не перезапрашиваем. */
  async loadLike(force = false, owner = confirmedHomeOwner()): Promise<void> {
    const seed = this.seed
    if (!seed || this.likeLoading) return
    if (!force && this.likeFor === seed.ref && this.like.length) return
    const current = captureLibraryScope()
    this.likeLoading = true
    let list: Track[] | null = null
    try {
      list = await api.similarTracks(seed.ref, PER_SEED + 10)
    } catch {
      list = null
    } finally {
      if (current()) this.likeLoading = false
    }
    if (!current()) return
    // пока грузили, выбрали другой трек — его запрос пропустили из-за флага, грузим заново
    if (this.seed?.ref !== seed.ref) return this.loadLike(force, owner)
    const related = list?.filter(x => x.ref !== seed.ref && eligibleMix(x)) ?? []
    // Keep source choice before the length/copy cleanup, then spread real related tracks.
    const distinct = curatedMix(related, preferredSource(), MAX_PER_ARTIST_LOOSE, related.length)
    this.like = curatedMix(cleanSimilar(distinct, MIX_LIMIT), preferredSource(), MAX_PER_ARTIST_LOOSE)
    this.likeFor = seed.ref
    if (list) await this.save(owner)
  }

  /** Выбор трека для «Похоже на трек» (запоминается в настройке) и пересборка. */
  async choose(track: Pick<Track, 'ref' | 'title' | 'artist' | 'cover_url'>) {
    settings.set('home.similar_seed', toSeed(track))
    this.like = []
    this.likeFor = null
    await this.loadLike()
  }

  // Подтверждение, появившееся во время запроса, не разрешает записать его результат.
  private async save(owner: string | null) {
    const current = captureLibraryScope()
    const version = ++this.write
    const snapshot: MixCache = {
      day: this.day || dayKey(),
      seed: this.likeFor,
      new: $state.snapshot(this.newTracks),
      fresh: $state.snapshot(this.fresh),
      capsuleReserve: $state.snapshot(this.capsuleReserve),
      like: $state.snapshot(this.like),
      why: $state.snapshot(this.reasons),
    }
    this.memory = snapshot
    if (!owner || confirmedHomeOwner() !== owner) return
    const key = await cacheKey(owner)
    if (key && current() && this.write === version && confirmedHomeOwner() === owner) storageSet(key, snapshot)
  }
}

export const mixes = new Mixes()
