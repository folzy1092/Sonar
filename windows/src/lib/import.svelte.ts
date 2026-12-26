// Текущий импорт по ссылке (экран pages/ImportPage). Живёт вне страницы: «Искать вручную» уводит в
// поиск, а «назад» возвращает к тому же импорту — с найденным, без нового чтения источника.
// Новый импорт останавливает прежний (оставшиеся треки прежнего не ищутся).
import { api, errorText, onImportProgress, type Playlist } from './api'
import { settings } from './settings.svelte'
import { bindImportScope } from './import-scope'
import { router } from '../app/router.svelte'
import { EMPTY_IMPORT, applyProgress, fromResult, importTracks, newJobId, type ImportState } from './import'
import { library } from './library.svelte'
import { myQuotasOn, mySubscription, quotaTestNote, testFreeOn } from './my-subscription.svelte'
import { importCap } from './subscription'
import { t } from './i18n.svelte'

class ImportJob {
  /** Ссылка (или ref) текущего импорта. */
  link = $state<string | null>(null)
  state = $state<ImportState>(EMPTY_IMPORT)
  error = $state<string | null>(null)
  running = $state(false)
  /** Сохранённый плейлист — кнопка становится «Открыть плейлист». */
  saved = $state<Playlist | null>(null)
  /** Сохранён не весь перенос (предел бесплатного): что сказать человеку; `null` — всё. */
  capped = $state<string | null>(null)
  private owner = ''
  private draftEpoch = 0
  private savingEpoch: number | null = null
  get revision() { return this.draftEpoch }
  private dispatched = false
  private job: string | null = null
  private off: (() => void) | null = null

  /** Начать импорт `link`; тот же, что уже открыт, — ничего не делать. */
  async start(link: string, force = false) {
    if (!force && link === this.link && !this.error) return
    this.stop()
    this.draftEpoch++
    // Поколение входа принадлежит черновику даже после остановки и ручной замены.
    this.owner = settings.verifiedProfileStamp() ?? ''
    this.link = link
    this.state = EMPTY_IMPORT
    this.error = null
    this.saved = null
    this.capped = null
    await this.run(link, false)
  }

  /** Продолжаем тот же снимок, не теряя готовые шаги и ручные замены. */
  async resume() {
    if (this.running || !this.link || !this.state.head || this.saved || !this.state.steps.includes(null)) return
    this.error = null
    await this.run(this.link, true)
  }

  private async run(link: string, resume: boolean) {
    const job = newJobId()
    this.job = job
    this.running = true
    const sub = onImportProgress((ev) => {
      if (ev.job !== job || this.job !== job || (resume && ev.kind === 'head')) return
      if (ev.kind === 'step') {
        // Svelte отслеживает отдельную позицию массива. Не копируем 10 000 элементов на каждый шаг.
        const { index } = ev.step
        if (Number.isInteger(index) && index >= 0 && index < this.state.steps.length && !this.state.steps[index])
          (this.state.steps as (typeof ev.step | null)[])[index] = ev.step
      } else this.state = applyProgress(this.state, ev)
    })
    this.off = sub.off
    try {
      await sub.ready
      if (this.job !== job || !this.running) return
      this.dispatched = true
      if (!resume) {
        const result = await api.importLink(link, job, this.owner)
        if (this.job === job) this.state = fromResult(result)
      } else {
        const { tracks, steps } = this.state
        const rows = tracks.flatMap((track, i) => steps[i] ? [] : [[i, track] as [number, typeof track]])
        const found = await api.importRetry(job, this.owner, rows)
        if (this.job !== job) return
        const remaining = new Set(rows.map(([index]) => index))
        const merged = Array.from(this.state.steps)
        for (const step of found) if (remaining.has(step.index)) merged[step.index] = step
        this.state = { ...this.state, steps: merged }
      }
    } catch (e) {
      if (this.job === job) this.error = errorText(e)
    } finally {
      if (this.job === job) this.finish()
    }
  }

  /** Новый заход по ссылке (Медиатека, поиск, плейлист сервиса): прочитать источник заново, даже если
   *  ссылка та же, — плейлист мог измениться. «Назад» из поиска сюда не ходит и видит прежний импорт. */
  reset() {
    this.draftEpoch++
    this.stop()
    this.owner = ''
    this.link = null
    this.state = EMPTY_IMPORT
    this.error = null
    this.saved = null
    this.capped = null
  }

  /** Остановить подбор пар (новый импорт или «Остановить»). */
  stop() {
    if (this.job && this.running && this.dispatched) void api.importCancel(this.job).catch(() => {})
    this.finish()
  }

  /** Сохранить найденное смешанным плейлистом. Без Sonar Deep (пределы включены или тест Free) — не больше
   *  `FREE_LIMITS.import_tracks` треков за раз и не сверх предела своих плейлистов; нельзя — `null` и тост. */
  async create(name: string): Promise<Playlist | null> {
    const head = this.state.head
    if (!head) throw new Error('Переносить нечего: ни один трек не нашёлся')
    // Страница могла открыться заново, пока прежний экземпляр сохраняет тот же черновик.
    if (this.saved || this.savingEpoch === this.draftEpoch || !library.roomForPlaylist()) return null
    const all = importTracks(this.state)
    const cap = importCap(all.length, mySubscription(), myQuotasOn())
    const epoch = this.draftEpoch
    let p: Playlist
    this.savingEpoch = epoch
    try {
      p = await api.importCreate(name, head.source, all.slice(0, cap), this.owner)
    } catch (e) {
      if (epoch !== this.draftEpoch) return null
      throw e
    } finally {
      if (this.savingEpoch === epoch) this.savingEpoch = null
    }
    if (epoch !== this.draftEpoch) return null
    this.capped = cap < all.length ? cappedText(cap, all.length) : null
    this.saved = p
    return p
  }

  private finish() {
    // После отмены уже отправленные шаги и итог команды могут прийти позднее.
    this.job = null
    this.dispatched = false
    this.running = false
    this.off?.()
    this.off = null
  }
}

/** «Перенесено 2000 из 2500…» — причина среза, в режиме тестирования Free — с его пометкой. */
function cappedText(n: number, total: number): string {
  const text = t('Перенесено {n} из {total}: без Sonar Deep — до {n} треков за раз', { n, total })
  return testFreeOn() ? `${t('Режим тестирования Free')}. ${text} ${quotaTestNote()}` : text
}

export const importJob = new ImportJob()
bindImportScope(() => { importJob.reset(); router.forgetImports() })

/** Открыть экран импорта по ссылке (или ref плейлиста / альбома сервиса) — всегда с новым чтением. */
export function openImport(link: string) {
  importJob.reset()
  router.go('import', link)
}
