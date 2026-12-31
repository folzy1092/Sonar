// Текущий импорт по ссылке (экран pages/ImportPage). Живёт вне страницы: «Искать вручную» уводит в
// поиск, а «назад» возвращает к тому же импорту — с найденным, без нового чтения источника.
// Новый импорт останавливает прежний (оставшиеся треки прежнего не ищутся).
import { api, errorText, onImportProgress, type Playlist, type Track, type ImportPreview } from './api'
import { restoreImport, type Draft, type Checkpoint, type SavedRow } from './import-checkpoint'
import { settings } from './settings.svelte'
import { offline } from './offline.svelte'
import { catalogExternalLink, appleCollectionUrl, blockedCatalogInput } from './catalog-external'
import { appleFileSource, type FileSource } from './apple-playlist-file'
import { bindImportScope } from './import-scope'
import { router } from '../app/router.svelte'
import { EMPTY_IMPORT, IMPORT_PAGE, applyProgress, fromResult, importSummary, importSelection, newJobId, type ImportState } from './import'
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
  retryError = $state<string | null>(null)
  recovered = $state.raw<Draft | null>(null)
  changed = $state(false)
  keepRepeats = $state(false)
  toggleRepeats() {
    if (!this.canEdit()) return
    this.keepRepeats = !this.keepRepeats
    this.review = null
  }

  review = $state.raw<(ImportPreview & { included: Set<number>; additions: Set<number> }) | null>(null)
  get reviewIssue() {
    if (!this.review?.added.length) return null
    const destination = this.review.playlist ? library.playlists.find(p => p.id === this.review?.playlist) : null
    return destination === undefined ? null : library.additionIssue(destination, this.review.added.length)
  }

  async preview() {
    if (!this.canEdit() || !this.state.head) return
    const epoch = this.revision
    const selection = importSelection(this.state, this.keepRepeats)
    const all = selection.tracks
    const tracks = all.slice(0,importCap(all.length,mySubscription(),myQuotasOn()))
    if (!tracks.length) return
    this.savingEpoch = epoch
    try {
      const plan = await api.importPreview(this.state.head.source,tracks,this.owner,this.keepRepeats)
      if (epoch !== this.revision) return
      this.review = { ...plan, included:new Set(selection.indices.slice(0, tracks.length)),
        additions:new Set(plan.added.map(i => selection.indices[i])) }
    } finally {
      if (this.savingEpoch === epoch) this.savingEpoch = null
    }
  }
  checkpointError = $state(false)
  private draftId = ''
  private dirty = new Set<number>()
  private writes = Promise.resolve()
  private checked = $state(0)
  private matched = $state(0)

  // Пока события поступают по одному, не обходим весь массив при каждой перерисовке.
  get summary() {
    if (!this.running) return importSummary(this.state)
    const total = this.state.tracks.length
    return { total, checked: this.checked, matched: this.matched, missing: [], done: !!this.state.head && this.checked === total }
  }

  private owner = ''
  private draftEpoch = $state(0)
  private savingEpoch = $state<number | null>(null)
  get saving() { return this.savingEpoch === this.draftEpoch }
  get revision() { return this.draftEpoch }
  private dispatched = false
  private job: string | null = null
  private off: (() => void) | null = null

  // Очередь сохраняет порядок begin → страницы → clear при запоздалых ответах IPC.
  private write(op: Checkpoint) {
    const send = api.importCheckpoint
    const { owner, revision } = this
    if (!send || !owner) return
    this.writes = this.writes.then(async () => { await send(owner, op) }).catch(() => {
      if (revision === this.revision) this.checkpointError = true
    })
  }

  private beginDraft() {
    if (!api.importCheckpoint || !this.state.head || !this.link) return
    this.draftId = newJobId()
    this.write({kind:'begin', link:this.link, id:this.draftId, head:this.state.head, tracks:this.state.tracks})
  }

  private flushDraft(all = false) {
    if (!this.draftId || !this.state.head) return
    if (all) this.state.steps.forEach((step, i) => { if (step) this.dirty.add(i) })
    let rows: SavedRow[] = []
    for (const i of this.dirty) {
      const step = this.state.steps[i]
      if (step) rows.push([step, this.state.manual?.[i] ?? null])
      if (rows.length === IMPORT_PAGE) {
        this.write({kind:'page', id:this.draftId, rows})
        rows = []
      }
    }
    if (rows.length) this.write({kind:'page', id:this.draftId, rows})
    this.dirty.clear()
  }

  async recover() {
    const draft = this.recovered
    if (!draft || !this.link || this.running) return
    const epoch = this.revision
    this.running = true
    this.retryError = null
    try {
      const [head,tracks] = appleFileSource(this.link) ? [draft.head,draft.tracks] : await api.importRefresh(this.link,this.owner)
      if (epoch !== this.revision) return
      const { state, changed } = restoreImport(draft,head,tracks)
      this.state = state
      this.changed = changed
      this.recovered = null
      this.beginDraft()
      this.flushDraft(true)
    } catch (e) {
      if (epoch === this.revision) this.retryError = errorText(e)
      return
    } finally {
      if (epoch === this.revision) this.running = false
    }
    await this.resume()
  }

  startAppleFile({head,tracks}:FileSource, stamp:string) {
    if (!appleFileSource(head.source) || !stamp || stamp!==settings.verifiedProfileStamp() || offline.on) return false
    this.reset()
    this.owner=stamp
    this.keepRepeats=true // preserve exported occurrences unless the listener opts out
    this.link=head.source
    this.state={head,tracks,steps:tracks.map(()=>null)}
    // A user selected a playlist and consented to matching, not to saving or uploading the file.
    this.beginDraft()
    void this.resume()
    return true
  }

  /** Начать импорт `link`; тот же, что уже открыт, — ничего не делать. */
  async start(link: string, force = false) {
    if ((!appleCollectionUrl(link) && catalogExternalLink(link)) || blockedCatalogInput(link)) return // External-only card: no reads, drafts or requests.
    link = appleCollectionUrl(link) ?? link
    if (!force && link === this.link && !this.error) return
    this.stop()
    this.draftEpoch++
    // Поколение входа принадлежит черновику даже после остановки и ручной замены.
    this.owner = settings.verifiedProfileStamp() ?? ''
    this.link = link
    this.state = EMPTY_IMPORT
    this.error = this.retryError = null
    this.saved = null
    this.capped = null
    this.recovered = null
    this.review = null
    this.keepRepeats = appleFileSource(link)
    this.changed = this.checkpointError = false
    this.draftId = ''
    if (!force && api.importCheckpoint && this.owner) {
      const epoch = this.revision
      await this.writes
      if (epoch !== this.revision) return
      try {
        const draft = await api.importCheckpoint(this.owner, {kind:'read',link})
        if (epoch !== this.revision) return
        if (draft) { this.recovered = draft; return }
      } catch {
        if (epoch !== this.revision) return
        this.checkpointError = true
      }
    }
    if (appleFileSource(link)) {this.error=t('Выбери XML плейлиста еще раз.');return}
    await this.run(link, false)
  }

  /** Продолжаем тот же снимок, не теряя готовые шаги и ручные замены. */
  async resume() {
    if (!this.canEdit() || !this.link || !this.state.steps.includes(null)) return
    this.error = null
    await this.run(this.link, true)
  }

  private canEdit() {
    return !!this.state.head && !this.running && !this.saved && this.savingEpoch !== this.draftEpoch
  }

  choose(index: number, track: Track | null, revision: number) {
    if (!this.canEdit() || revision !== this.revision || !this.state.steps[index] || this.state.steps[index]?.status === 'kept' || !Number.isInteger(index)) return
    const manual = { ...this.state.manual }
    if (track === null) delete manual[index]
    else if (track.available && track.ref) manual[index] = track
    else return
    this.review = null
    this.state = { ...this.state, manual }
    if (this.draftId) { this.dirty.add(index); this.flushDraft() }
  }

  async retryMissing() {
    if (!this.canEdit() || !this.link || !this.summary.missing.length) return
    await this.run(this.link, true, true)
  }

  private async run(link: string, resume: boolean, missing = false) {
    this.review = null
    this.retryError = null
    if (offline.on) {
      const reason = t('Выйди из офлайна, чтобы продолжить поиск.')
      if (resume || this.state.head) this.retryError = reason
      else this.error = reason
      return
    }
    const { checked, matched } = importSummary(this.state)
    this.checked = checked
    this.matched = matched
    const requested = new Set<number>()
    if (resume) this.state.steps.forEach((step, i) => {
      if (!this.state.manual?.[i] && (missing ? step?.status === 'missing' : step === null)) requested.add(i)
    })
    const pending = new Set(requested)
    const job = newJobId()
    this.job = job
    this.running = true
    const sub = onImportProgress((ev) => {
      if (ev.job !== job || this.job !== job || (resume && ev.kind === 'head')) return
      if (ev.kind === 'step') {
        // Svelte отслеживает отдельную позицию массива. Не копируем 10 000 элементов на каждый шаг.
        const { index } = ev.step
        if (!Number.isInteger(index) || index < 0 || index >= this.state.steps.length) return
        if (resume ? !pending.delete(index) : !!this.state.steps[index]) return
        if (!this.state.steps[index]) this.checked++
        if (ev.step.status !== 'missing') this.matched++
        const steps = this.state.steps as (typeof ev.step | null)[]
        steps[index] = ev.step
        if (this.draftId) {
          this.dirty.add(index)
          if (this.dirty.size >= IMPORT_PAGE) this.flushDraft()
        }
      } else {
        this.state = applyProgress(this.state, ev)
        this.beginDraft()
      }
    })
    this.off = sub.off
    try {
      await sub.ready
      if (this.job !== job || !this.running) return
      if (offline.on) throw new Error(t('Выйди из офлайна, чтобы продолжить поиск.'))
      this.dispatched = true
      if (!resume) {
        const result = await api.importLink(link, job, this.owner)
        if (this.job === job) {
          this.state = fromResult(result)
          if (!this.draftId) this.beginDraft()
          if (this.draftId && this.checked !== result.steps.length) {
            for (const step of result.steps) this.dirty.add(step.index)
          }
        }
      } else {
        const rows: [number, Track][] = Array.from(requested, i => [i, this.state.tracks[i]])
        const found = await api.importRetry(job, this.owner, rows)
        if (this.job !== job) return
        const merged = Array.from(this.state.steps)
        for (const step of found) if (pending.delete(step.index)) {
          merged[step.index] = step
          if (this.draftId) this.dirty.add(step.index)
        }
        this.state = { ...this.state, steps: merged }
        if (pending.size) this.retryError = t('Получена только часть ответа. Сохранили готовые строки. Повтори поиск для остальных.')
      }
    } catch (e) {
      if (this.job === job) {
        if (resume || this.state.head) this.retryError = errorText(e)
        else this.error = errorText(e)
      }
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
    this.draftId = ''
    this.recovered = null
    this.review = null
    this.keepRepeats = false
    this.changed = this.checkpointError = false
    this.link = null
    this.state = EMPTY_IMPORT
    this.error = this.retryError = null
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
    if (this.running || this.saved || this.savingEpoch === this.draftEpoch) return null
    const selection = importSelection(this.state, this.keepRepeats)
    const all = selection.tracks
    const epoch = this.draftEpoch
    let p: Playlist
    let cap: number
    this.savingEpoch = epoch
    try {
      // Предел операции ограничивает проверенную выборку. Место в списке занимают только новые вхождения.
      const review = this.review
      if (review?.playlist && myQuotasOn() && review.added.length) {
        const destination = await api.playlist(review.playlist)
        if (epoch !== this.draftEpoch || review !== this.review || destination.id !== review.playlist) return null
        const issue = library.additionIssue(destination, review.added.length)
        if (issue) throw new Error(issue)
      }
      cap = importCap(all.length, mySubscription(), myQuotasOn())
      if (review && review.included.size !== cap) {
        throw new Error(t('Источник изменился. Проверь список перед импортом.'))
      }
      if (!review?.playlist && !library.roomForPlaylist(review?.added.length ?? cap)) return null
      p = review
        ? await api.importCreate(name, head.source, all.slice(0, cap), this.owner, review.stamp, this.keepRepeats)
        : await api.importCreate(name, head.source, all.slice(0, cap), this.owner)
    } catch (e) {
      if (epoch !== this.draftEpoch) return null
      this.review = null
      throw e
    } finally {
      if (this.savingEpoch === epoch) this.savingEpoch = null
    }
    if (epoch !== this.draftEpoch) return null
    this.capped = cap < all.length ? cappedText(cap, all.length) : null
    this.saved = p
    if (this.draftId) this.write({kind:'clear',id:this.draftId})
    this.draftId = ''
    return p
  }

  private finish() {
    this.flushDraft()
    this.dirty.clear()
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

/** Открыть экран импорта по ссылке (или ref плейлиста / альбома сервиса) — при смене страницы читаем заново. */
export function openAppleFile(source:FileSource, stamp:string) {
  if (importJob.startAppleFile(source,stamp)) router.go('import',source.head.source)
}

export function openImport(link: string) {
  // Never retain an unsupported/private catalog link in route or a draft. Public Apple links
  // are stripped of tracking information before the authenticated catalog request.
  link = blockedCatalogInput(link) ? 'catalog:unsupported' : appleCollectionUrl(link) ?? catalogExternalLink(link)?.url ?? link
  // У текущего маршрута не будет повторного монтирования страницы.
  if (router.page === 'import' && router.param === link && importJob.link === link) return
  importJob.reset()
  if (router.page === 'import' && router.param === link) void importJob.start(link)
  else router.go('import', link)
}
