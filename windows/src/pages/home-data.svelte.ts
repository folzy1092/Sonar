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
import { firstArtists } from '../lib/first-artists.svelte'
import { offline } from '../lib/offline.svelte'
import { ACCOUNT_SERVICES, isLocalRef, statusOf } from '../lib/services'

const TTL = 15 * 60_000
/** Сколько недавнего держим: подборка «Недавнее» и затравки «Похоже на». */
const RECENT = 50
/** «Похоже на»: сколько исполнителей из недавнего и сколько похожих на трек каждого. */
const SIMILAR_SEEDS = 3
const SIMILAR_PER_SEED = 16
const WEEK = 7 * 24 * 3600_000

/** Часть суток для приветствия и подборки. Подписи DAYPART_TEXT — ключи перевода, `t()` при показе. */
export type Daypart = 'morning' | 'day' | 'evening' | 'night'

export function daypart(hour: number): Daypart {
  if (hour >= 5 && hour < 12) return 'morning'
  if (hour >= 12 && hour < 18) return 'day'
  if (hour >= 18 && hour < 23) return 'evening'
  return 'night'
}

export const DAYPART_TEXT: Record<Daypart, { hello: string; mix: string }> = {
  morning: { hello: 'Доброе утро', mix: 'Твоё утро' },
  day: { hello: 'Добрый день', mix: 'Твой день' },
  evening: { hello: 'Добрый вечер', mix: 'Твой вечер' },
  night: { hello: 'Доброй ночи', mix: 'Твоя ночь' },
}

/** Релизы за последние 7 дней (по дате выхода `released`, `YYYY-MM-DD`), новые первыми. */
export function weekReleases(list: Album[], now = Date.now()): Album[] {
  return list.filter((a) => {
    if (!a.released) return false
    const t = Date.parse(`${a.released}T00:00:00`)
    return Number.isFinite(t) && t <= now && now - t < WEEK
  })
}

const MONTHS = ['янв', 'фев', 'мар', 'апр', 'мая', 'июн', 'июл', 'авг', 'сен', 'окт', 'ноя', 'дек']

/** Подпись даты выхода: «сегодня», «вчера», «12 ноя». */
export function releaseLabel(released: string | null | undefined, now = new Date()): string | undefined {
  if (!released) return undefined
  const [y, m, d] = released.split('-').map(Number)
  if (!y || !m || !d) return undefined
  const day = (x: Date) => Date.UTC(x.getFullYear(), x.getMonth(), x.getDate())
  const diff = Math.round((day(now) - Date.UTC(y, m - 1, d)) / 86_400_000)
  if (diff === 0) return t('сегодня')
  if (diff === 1) return t('вчера')
  return `${d} ${t(MONTHS[m - 1])}${y !== now.getFullYear() ? ` ${y}` : ''}`
}

class Home {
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

  async load() {
    this.loading = !this.recent.length
    try {
      ;[this.recent, this.mix] = await Promise.all([api.recentTracks(RECENT), api.daypartMix(24).catch(() => [])])
    } catch {
      // вне приложения — пусто
    } finally {
      this.loading = false
    }
    void this.loadAccount()
    void this.loadReleases()
    void this.loadSimilar()
  }

  private async loadAccount() {
    try {
      const s = await api.servicesStatus()
      // первый по порядку реестра подключённый сервис с именем аккаунта (SoundCloud, потом Яндекс)
      this.account = ACCOUNT_SERVICES.map((svc) => statusOf(s, svc)).find((a) => a?.connected && a.name) ?? null
    } catch {
      this.account = null
    }
  }

  private async loadReleases() {
    if (this.releasesLoading || (this.releases.length && Date.now() - this.releasesAt < TTL)) return
    this.releasesLoading = true
    try {
      this.releases = await api.homeReleases()
      this.releasesAt = Date.now()
    } catch {
      // нет сети или сервисов — ряд покажет подсказку
    } finally {
      this.releasesLoading = false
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
    const current = () => generation === this.similarEpoch && id === (account.user?.id ?? null) && !offline.on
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
