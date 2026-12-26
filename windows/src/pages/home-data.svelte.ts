// Данные главной: подборка под время суток и недавнее (локальная история), релизы недели тех, на
// кого стоят лайки, «Похоже на» трёх последних исполнителей, аккаунт для приветствия. Сетевое держим 15 минут,
// чтобы возврат на главную был мгновенным. Тренды, плейлисты пользователей и чарты Sonar — с
// сервера (API.md §5а), до него эти ряды показывают заготовку.
import { api, type Album, type ArtistRef, type ServiceStatus, type Track } from '../lib/api'
import { seedArtists, similarRow } from '../lib/home-mixes'
import { relatedLookup } from '../lib/artist-map/api'
import { t } from '../lib/i18n.svelte'
import { levelFor, levelOf } from '../lib/artist-prefs-core'
import { settings } from '../lib/settings.svelte'
import { account } from '../lib/account.svelte'
import { captureLibraryScope, onLibraryScopeChange } from '../lib/library-scope'
import { firstArtists } from '../lib/first-artists.svelte'
import { offline } from '../lib/offline.svelte'
import { ACCOUNT_SERVICES, isLocalRef, statusOf } from '../lib/services'

const TTL = 15 * 60_000
/** Сколько недавнего держим: подборка «Недавнее» и затравки «Похоже на». */
const RECENT = 50
/** «Похоже на»: сколько исполнителей из недавнего и сколько похожих на трек каждого. */
const SIMILAR_SEEDS = 3
const SIMILAR_PER_SEED = 16
// Локальная календарная дата. UTC используется только для арифметики дат без переходов на летнее время.
const localDay = (d: Date) => Date.UTC(d.getFullYear(), d.getMonth(), d.getDate())
export function releaseDays(now = new Date()): string[] {
  const today = localDay(now)
  return Array.from({ length: 7 }, (_, i) => new Date(today - i * 86_400_000).toISOString().slice(0, 10))
}

export { DAYPART_TEXT, daypart, type Daypart } from '../lib/home-clock'

/** Релизы за последние 7 дней (по дате выхода `released`, `YYYY-MM-DD`), новые первыми. */
export function weekReleases(list: Album[], now = Date.now()): Album[] {
  const days = new Set(releaseDays(new Date(now)))
  const seen = new Set<string>()
  return list.filter(a => a.released && days.has(a.released))
    .sort((a, b) => b.released!.localeCompare(a.released!))
    .filter(a => {
      if (seen.has(a.ref)) return false
      seen.add(a.ref)
      return true
    }).slice(0, 20)
}

const MONTHS = ['янв', 'фев', 'мар', 'апр', 'мая', 'июн', 'июл', 'авг', 'сен', 'окт', 'ноя', 'дек']

/** Подпись даты выхода: «сегодня», «вчера», «12 ноя». */
export function releaseLabel(released: string | null | undefined, now = new Date()): string | undefined {
  if (!released || !/^\d{4}-\d{2}-\d{2}$/.test(released)) return undefined
  const [y, m, d] = released.split('-').map(Number)
  const date = Date.UTC(y, m - 1, d)
  if (new Date(date).toISOString().slice(0, 10) !== released) return undefined
  const diff = (localDay(now) - date) / 86_400_000
  if (diff === 0) return t('сегодня')
  if (diff === 1) return t('вчера')
  return `${d} ${t(MONTHS[m - 1])}${y !== now.getFullYear() ? ` ${y}` : ''}`
}

/** Метка профиля подтверждает область в текущем процессе. После перезапуска её номер может повториться. */
export function confirmedHomeOwner(): string | null {
  if (!account.signedIn || !account.server || !account.user?.id || !settings.loaded ||
      settings.loadFailed || !settings.verifiedProfileStamp()) return null
  return JSON.stringify([account.server, account.user.id])
}

class Home {
  revision = $state(0)
  private read = 0

  constructor() {
    onLibraryScopeChange(changed => {
      this.revision++
      this.read++
      this.similarEpoch++
      this.loading = this.releasesLoading = this.similarLoading = false
      if (!changed && confirmedHomeOwner()) return
      this.account = null
      this.recent = []
      this.mix = []
      this.releases = []
      this.releasesAt = 0
      this.similar = []
      this.similarArtists = []
      this.similarAccount = null
      this.similarKey = this.similarStarter = ''
    })
  }

  recent = $state<Track[]>([])
  /** Подборка под время суток (`daypart_mix`). */
  mix = $state<Track[]>([])
  releases = $state<Album[]>([])
  similar = $state<Track[]>([])
  /** Исполнители, на которых похож ряд «Похоже на» (аватар и имя кликабельны). */
  similarArtists = $state<ArtistRef[]>([])
  account = $state<ServiceStatus | null>(null)
  loading = $state(false)
  releasesLoading = $state(false)
  similarLoading = $state(false)

  private releasesAt = 0
  private similarKey = ''
  private similarAccount: string | null = null
  private similarStarter = ''
  private similarEpoch = 0

  async load(): Promise<boolean> {
    const scope = captureLibraryScope()
    const read = ++this.read
    const current = () => scope() && read === this.read
    this.loading = !this.recent.length
    try {
      const [recent, mix] = await Promise.all([api.recentTracks(RECENT), api.daypartMix(90).catch(() => [])])
      if (!current()) return false
      this.recent = recent
      this.mix = mix
    } catch {
      // вне приложения — пусто
    } finally {
      if (current()) this.loading = false
    }
    if (!current() || offline.on) return false
    void this.loadAccount(current)
    void this.loadReleases()
    void this.loadSimilar()
    return true
  }

  private async loadAccount(current: () => boolean) {
    try {
      const s = await api.servicesStatus()
      if (!current()) return
      // первый по порядку реестра подключённый сервис с именем аккаунта (SoundCloud, потом Яндекс)
      this.account = ACCOUNT_SERVICES.map((svc) => statusOf(s, svc)).find((a) => a?.connected && a.name) ?? null
    } catch {
      if (current()) this.account = null
    }
  }

  async loadReleases() {
    const now = new Date()
    if (this.releasesLoading || (this.releases.length && now.getTime() - this.releasesAt < TTL
      && localDay(new Date(this.releasesAt)) === localDay(now))) return
    const current = captureLibraryScope()
    this.releasesLoading = true
    try {
      const releases = await api.homeReleases(releaseDays(now))
      if (!current()) return
      this.releases = releases
      this.releasesAt = now.getTime()
    } catch {
      // нет сети или сервисов — ряд покажет подсказку
    } finally {
      if (current()) this.releasesLoading = false
    }
  }

  /** «Похоже на»: стартовые артисты только пока не хватает реальных затравок, не подменяют историю. */
  async loadSimilar() {
    if (offline.on) return
    const id = account.user?.id ?? null
    const terms = settings.get('wave.artist_prefs') ?? {}
    const recent = seedArtists(this.recent.filter((x) => !isLocalRef(x.ref) && levelFor(terms, x) !== 'never'), SIMILAR_SEEDS)
    const chosen = firstArtists.selected.filter((a) => levelOf(terms, a.name) !== 'never' && !recent.some((x) => x.artist.ref === a.ref))
      .slice(0, Math.max(0, SIMILAR_SEEDS - recent.length))
    const chosenKey = chosen.map((a) => a.ref).join('|')
    const key = recent.map((s) => s.track.ref).join('|') + ':' + chosenKey
    if (this.similarAccount === id && this.similarKey === key && (this.similar.length || this.similarLoading)) return
    if (this.similarAccount !== id || this.similarStarter !== chosenKey) {
      this.similar = []
      this.similarArtists = []
    }
    const generation = ++this.similarEpoch
    const scope = captureLibraryScope()
    const current = () => scope() && generation === this.similarEpoch && id === (account.user?.id ?? null) && !offline.on
    this.similarAccount = id
    this.similarStarter = chosenKey
    this.similarKey = key
    this.similarLoading = Boolean(recent.length || chosen.length)
    if (!this.similarLoading) return
    try {
      const starters = chosen.length ? await firstArtists.samples(chosen).catch(() => []) : []
      if (!current()) return
      const seeds = [...recent, ...starters]
      if (!seeds.length) return
      const names = seeds.map((s) => s.artist.name)
      const [results, related, disliked] = await Promise.all([
        Promise.allSettled(seeds.map((s) => api.similarTracks(s.track.ref, SIMILAR_PER_SEED))),
        relatedLookup(names),
        api.dislikedRefs().catch(() => []),
      ])
      if (!current()) return
      const pools = results.flatMap((r) => (r.status === 'fulfilled' ? [r.value.filter((tr) => levelFor(terms, tr) !== 'never')] : []))
      this.similar = similarRow(
        pools, [...this.recent.map((x) => x.ref), ...disliked], undefined, names.flatMap(related),
      )
      this.similarArtists = seeds.filter((_, n) =>
        results[n]?.status === 'fulfilled' && results[n].value.length > 0).map((s) => s.artist)
    } catch {
      if (current()) this.similar = []
    } finally {
      if (generation === this.similarEpoch) this.similarLoading = false
    }
  }
}

export const home = new Home()
