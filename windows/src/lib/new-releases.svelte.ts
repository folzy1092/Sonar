// «Новинки» (колокольчик справа сверху, app/ReleasesBell.svelte): у любимых исполнителей вышел трек,
// сингл или альбом — Sonar сам это замечает, сервер не нужен: при запуске (через полминуты, чтобы не мешать
// загрузке) и дальше раз в 3 часа ядро собирает ленту (`release_feed`), здесь из неё берутся релизы
// за последнюю неделю, которых пользователь ещё не видел. Про самый свежий — тост «У … вышел …».
// Что уже видели и о чём уже был тост — в базе Sonar (настройки `notify.releases_seen` / `notify.releases_toasted`,
// синкаются между устройствами: пришедшее с сервера объединяется с локальным, не затирает его — store/sync.rs):
// localStorage WebView их не удерживал, и одна и та же плашка вылезала при каждом запуске.
// Выключатель — Уведомления → «Новинки исполнителей».
// Зеркала: iPhone — `ios/Sonar/App/ReleaseNotifier.swift`, Android — `android/app/src/main/java/com/folzy/sonar/core/home/ReleaseNotifier.kt`
// (уведомление вместо тоста); правила менять во всех местах.
import { captureLibraryScope, onLibraryScopeChange } from './library-scope'
import { tasteAuto } from './taste-auto.svelte'
import { api, type ReleaseItem } from './api'
import { settings } from './settings.svelte'
import { macNotify } from './mac-notifications'
import { toast } from './toast.svelte'
import { groupKnown, groupMarks, groupReleases, type ReleaseGroup } from './release-groups'
import { tracksText } from './format'
import { t } from './i18n.svelte'
import { openRef } from '../app/router.svelte'
import { player } from '../player/player.svelte'

const WEEK = 7 * 24 * 60 * 60 * 1000
/** Прежнее место (до 2026-11-29): читается при запуске и объединяется с памятью из базы, чтобы после обновления
 *  не показать всё заново. Не стирается — объединение без повторов, вреда нет. */
const LEGACY_SEEN = 'sonar.releases.seen'
const LEGACY_TOASTED = 'sonar.releases.toasted'
const SEEN_SETTING = 'notify.releases_seen'
/** О каких релизах уже был тост — второй раз не показываем, даже если колокольчик не открывали. */
const TOASTED_SETTING = 'notify.releases_toasted'
/** Лента — до 60 релизов, свежее недели: трёх сотен хватает с запасом. */
export const SEEN_MAX = 300
const FIRST_DELAY = 30_000
/** «Обновить» на странице исполнителя пересчитывает ленту не чаще раза в 5 минут (COMMUNITY Э9). */
export const AFTER_PAGE_GAP = 5 * 60 * 1000
const EVERY = 3 * 60 * 60 * 1000

/** Вышло за последнюю неделю (по дате выхода, в будущем — не считается). */
export function isFresh(released: string, now = Date.now()): boolean {
  const at = Date.parse(`${released}T00:00:00`)
  return Number.isFinite(at) && at <= now && now - at < WEEK
}

/** Свежие релизы, которых ещё не видели, — новые первыми (лента уже отсортирована). */
export function unseenFresh(items: readonly ReleaseItem[], seen: ReadonlySet<string>, now = Date.now()): ReleaseItem[] {
  return items.filter((i) => isFresh(i.released, now) && !seen.has(i.ref))
}

/** Про что показать тост: самый свежий непросмотренный, если тоста о нём ещё не было. */
export function toastPick(unseen: readonly ReleaseItem[], toasted: ReadonlySet<string>): ReleaseItem | undefined {
  const top = unseen[0]
  return top && !toasted.has(top.ref) ? top : undefined
}

/** Запомнить ещё `add`: без повторов, не длиннее `max` — выпадают самые старые. Мусор (не строки) отбрасывается. */
export function remember(known: unknown, add: unknown, max = SEEN_MAX): string[] {
  const strings = (v: unknown) => (Array.isArray(v) ? v.filter((x): x is string => typeof x === 'string') : [])
  return [...new Set([...strings(known), ...strings(add)])].slice(-max)
}

function readLegacy(key: string): string[] {
  try {
    return remember(JSON.parse(localStorage.getItem(key) ?? '[]'), [])
  } catch {
    return []
  }
}

export class NewReleases {
  /** Свежие за неделю — список во всплывашке колокольчика, пачками: альбом — одна строка (FIXES Э5в §2). */
  fresh = $state<ReleaseGroup[]>([])
  /** Ещё не открытые — число на колокольчике. */
  unread = $state(0)
  /** Что было новым, когда колокольчик открыли, — эти строки отмечены точкой до следующего открытия. */
  marked = $state<ReadonlySet<string>>(new Set())
  private seen: string[] = []
  private unseen = $state<ReadonlySet<string>>(new Set())

  isNew(group: ReleaseGroup) { return this.unseen.has(group.key) }

  feed(onlyNew: boolean, tracks: boolean) {
    return this.fresh.filter(group => (!onlyNew || this.isNew(group)) && (!tracks || group.kind !== 'album'))
  }

  private updateUnread() {
    const seen = new Set(this.seen)
    this.unseen = new Set(this.fresh.filter(group => !groupKnown(group,seen)).map(group => group.key))
    this.unread = this.unseen.size
  }

  markOne(group: ReleaseGroup) {
    if (settings.loadFailed || !this.fresh.some(row => row.key === group.key)) return
    this.refresh()
    const refs = groupMarks(group)
    this.seen = remember(this.seen, refs)
    this.toasted = remember(this.toasted, refs)
    settings.set(SEEN_SETTING, this.seen)
    settings.set(TOASTED_SETTING, this.toasted)
    this.updateUnread()
  }
  private toasted: string[] = []
  private restored: Promise<void> | null = null
  private checking: Promise<void> | null = null
  private timer: ReturnType<typeof setInterval> | null = null
  private afterPageAt = -Infinity

  start() {
    if (this.timer) return
    onLibraryScopeChange(changed => {
      if (!changed) return
      this.restored = null
      this.checking = null
      this.fresh = []
      this.seen = this.toasted = []
      this.marked = new Set()
      this.updateUnread()
      this.afterPageAt = -Infinity
    })
    setTimeout(() => void this.check(), FIRST_DELAY)
    this.timer = setInterval(() => void this.check(), EVERY)
  }

  /** Настройки загружены (и разово прочитано прежнее место в localStorage); до этого ничего не показываем и не затираем. */
  private restore(): Promise<void> {
    const current = captureLibraryScope()
    this.restored ??= settings.load().then(() => {
      if (!current() || !settings.primaryLibrary) return
      this.seen = readLegacy(LEGACY_SEEN)
      this.toasted = readLegacy(LEGACY_TOASTED)
    })
    return this.restored
  }

  /** Свежая память: пока приложение работает, синк приносит в базу чужие отметки — читаем её перед каждым сравнением
   *  и записью, иначе в базу уйдёт копия, прочитанная при запуске, поверх слитой. Без пауз (`await`) до записи. */
  private refresh() {
    this.seen = remember(settings.get(SEEN_SETTING), this.seen)
    this.toasted = remember(settings.get(TOASTED_SETTING), this.toasted)
  }

  /** Проверить ленту. Вторая проверка, пока идёт первая, ждёт её же: иначе обе решат, что тоста ещё не было. */
  check(): Promise<void> {
    if (this.checking) return this.checking
    const job = this.run().finally(() => {
      if (this.checking === job) this.checking = null
    })
    this.checking = job
    return job
  }

  private async run() {
    const current = captureLibraryScope()
    await this.restore()
    if (!current()) return
    // настройки не прочитались — память неизвестна: молчим и ничего в неё не пишем (иначе затрём её пустой)
    if (settings.loadFailed || !settings.get('notify.releases')) return
    // чьи новинки — по оттенкам вкуса (TASTE_AUTO §2.5): один случайный лайк больше не зовёт артиста каждый день
    const filter = await tasteAuto.releaseFilter().catch(() => null)
    if (!current()) return
    const items = await api.releaseFeed(filter ?? undefined).catch(() => null)
    if (!items || !current() || !settings.get('notify.releases')) return
    // одна запись на альбом / на треки исполнителя за день; память — по ключу записи (дописанные треки не напоминают),
    // и она едет синком: что увидел или о чём узнал на телефоне, ПК второй раз не покажет
    this.fresh = groupReleases(items).filter((g) => isFresh(g.released))
    this.refresh() // синк мог принести отметки, пока шёл запрос ленты
    const seen = new Set(this.seen)
    const unseen = this.fresh.filter((g) => !groupKnown(g, seen))
    this.updateUnread()
    const top = unseen[0] && !groupKnown(unseen[0], new Set(this.toasted)) ? unseen[0] : undefined
    if (top) {
      // тост — один раз на запись, и «уведомили» только о ней; число на колокольчике остаётся, пока его не открыли
      this.toasted = remember(this.toasted, groupMarks(top))
      settings.set(TOASTED_SETTING, this.toasted)
      macNotify('release')
      toast.show(releaseText(top), 6000, { label: t('Открыть'), run: () => current() && this.open(top) })
    }
  }

  /** После «Обновить» на странице исполнителя (COMMUNITY Э9): вышел трек минуту назад — колокольчик узнаёт сразу,
   *  но не чаще раза в 5 минут (лента — запросы ко всем любимым исполнителям). `false` — пропущено. */
  checkAfterPage(now = Date.now()): boolean {
    if (now - this.afterPageAt < AFTER_PAGE_GAP) return false
    this.afterPageAt = now
    void this.check()
    return true
  }

  /** Отметить только видимые строки. Скрытые фильтром останутся новыми. */
  markSeen(rows = this.fresh) {
    if (!rows.length || settings.loadFailed) return
    this.refresh()
    const known = new Set(this.seen)
    const refs = rows.flatMap(groupMarks)
    this.marked = new Set(rows.filter((g) => !groupKnown(g, known)).map((g) => g.ref))
    if (!this.marked.size) return this.updateUnread()
    this.seen = remember(this.seen, refs)
    this.toasted = remember(this.toasted, refs)
    settings.set(SEEN_SETTING, this.seen)
    settings.set(TOASTED_SETTING, this.toasted)
    this.updateUnread()
  }

  /** Альбом — его страница; треки исполнителя за день — играют списком; один трек — сразу играет. */
  open(group: ReleaseGroup) {
    this.markOne(group)
    const tracks = group.items.flatMap((x) => (x.kind === 'track' && x.track ? [x.track] : []))
    if (group.kind !== 'album' && tracks.length) void player.playList(tracks, 0, 'releases', t('Новинки'))
    else openRef(group.ref)
  }
}

export const newReleases = new NewReleases()

/** Текст тоста: альбом — «вышел альбом · N треков», пачка SoundCloud — «выложил N треков», один релиз — как раньше. */
export function releaseText(g: ReleaseGroup): string {
  if (g.kind === 'album' && g.count > 1)
    return t('У {artist} вышел альбом «{title}» · {n}', { artist: g.artist, title: g.title, n: tracksText(g.count) })
  if (g.kind === 'tracks') return t('{artist} выложил {n}', { artist: g.artist, n: tracksText(g.count) })
  return t('У {artist} вышел «{title}»', { artist: g.artist, title: g.title })
}
