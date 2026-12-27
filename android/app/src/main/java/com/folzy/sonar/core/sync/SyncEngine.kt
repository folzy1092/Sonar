package com.folzy.sonar.core.sync

import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.providers.Journal
import java.io.File
import java.io.IOException
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

// Движок синка — порт `ios/Sonar/Core/Sync/SyncEngine.swift` (на ПК — `sync_once` в `windows/src-tauri/src/sync.rs` и
// `store/sync.rs`). **Правила слияния, курсора, порции пуша, защиты от массового удаления, повтора «чужого» и докачки блобов
// менять во всех местах: iOS (ios/Sonar/Core/Sync), Windows (windows/src-tauri/src/sync.rs, store/sync.rs), Android.**
// Защита от массового удаления — ещё и `server/sonar/sync.py` `MASS_DELETE_*`.
//
// Отличие от iPhone — потоки. Там движок на `@MainActor`, здесь его зовут с фоновых корутин: состояние журнала и файл
// держит один замок (`synchronized`, входящий — `apply` зовёт `scan`). Замок берётся только на синхронные участки; по сети
// движок идёт без замка, как `@MainActor` не держит себя через `await`. Адаптеры хранилищ вызываются ПОД замком: из них
// нельзя ждать другой поток, который сам ждёт движок. Файл журнала пишется целиком во временный и переименовывается.
// Порядок замков всегда движок → хранилище (`LibraryStore.applySynced` берёт свой замок под замком движка); хранилище движок
// не зовёт, а правки из интерфейса берут только замок хранилища. Выход из аккаунта (`reset`) увеличивает поколение: обмен,
// начатый до него, перед каждым применением и записью журнала под замком сверяет поколение и, если оно сменилось, выходит
// молча — иначе он дописал бы старые строки и курсор в журнал нового аккаунта. Сброшенный движок мёртв (`closed`): общий
// `sync.json` уже принадлежит движку нового аккаунта, поэтому его публичные входы ничего не пишут.

/** Хранилище телефона глазами синка: снимок своих строк и применение пришедших. Вызывается под замком движка, из любого потока. */
interface SyncAdapter {
    /** Типы операций (`like`, `setting`…), за которые отвечает адаптер. */
    val types: Set<String>

    /**
     * Текущее состояние: (тип, ключ) → значение в формате API.md §6. `journal` — прошлые значения (например, `added_at`
     * лайка, которого хранилище не помнит); живёт на время вызова.
     */
    fun snapshot(journal: SyncJournalView): Map<SyncKey, JsonElement>

    /**
     * Применить пришедшее (`JsonNull` — удалить). `false` — телефон такое хранить не умеет (строка останется в журнале
     * «чужой»). `journal` уже содержит это изменение.
     */
    fun apply(change: SyncChange, journal: SyncJournalView): Boolean

    /** Локальная правка остаётся приоритетной, входящую альтернативу можно сохранить для сравнения. */
    fun conflict(change: SyncChange, journal: SyncJournalView) = Unit

    /**
     * Применить несколько живых изменений разом (возврат лайков, которые защита от массового удаления не дала снять):
     * адаптер, который умеет, пишет хранилище один раз. Вернёт, сколько строк хранилище приняло.
     */
    fun applyBatch(changes: List<SyncChange>, journal: SyncJournalView): Int = changes.count { apply(it, journal) }

    /**
     * Пачка `pull` разобрана: отложенное применить разом и вернуть строки, которые хранилище теперь держит (они перестают быть
     * «чужими»). Так делают плейлисты: элементы приходят раньше самого плейлиста. Остальным адаптерам не нужно.
     */
    fun finishApply(journal: SyncJournalView): Set<SyncKey> = emptySet()

    /** Строку больше не держим ни у себя, ни в журнале и не шлём на её месте удаление (старше срока хранения). */
    fun isExpired(key: SyncKey, value: JsonElement): Boolean = false

    /**
     * `false` — хранилище сейчас не знает своего состояния (медиатека без базы): снимок не снимаем, иначе пустое хранилище
     * разослало бы удаление всего. Пришедшее применяется как обычно.
     */
    val canScan: Boolean get() = true
}

/**
 * Обмен с сервером — порт `sync_once`: отправить своё пачками, отправить прослушивания, забрать чужое. Журнал пишется в
 * файл после каждого шага.
 *
 * [plays] — прослушивания строго после метки (мс), по возрастанию `playedAt`. [scope] — где живёт докачка блобов.
 */
class SyncEngine(
    val deviceId: String,
    private val adapters: List<SyncAdapter>,
    private val file: File? = null,
    blobDir: File = File(System.getProperty("java.io.tmpdir"), "sync-blobs"),
    private val plays: ((Long) -> List<PlayUpload>)? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: Journal = Journal.None,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    retryPauseMs: Long = BlobDownloader.RETRY_PAUSE_MS,
) {
    private val lock = Any()
    private val state: SyncJournal = loadJournal()

    /** Поколение журнала меняется при [reset] и смене стороны обмена. Только под [lock]. */
    private var generation = 0

    /** До завершения «Получить всё» временный сдвиг pushedRev видит только движок, на диск идёт прежний. Под [lock]. */
    private var takingFrom: Long? = null

    /** [reset] был: движок мёртв, в общий `sync.json` не пишет (там уже журнал нового аккаунта). Только под [lock]. */
    private var closed = false

    /** Обмен начат до [reset] (или после него) — дальше он ничего не применяет и не пишет. Внутренний: наружу не выходит. */
    private class StaleExchange : RuntimeException()
    private val blobs = BlobDownloader(blobDir, retryPauseMs) { log.warn(it) }

    /** Сколько раз тело не сошлось по sha256 (на запуск); после [BLOB_MAX_MISMATCH] ожидание снимается. Под замком. */
    private val blobMismatch = HashMap<String, Int>()
    private var blobJob: Job? = null

    /** До какого момента (мс, `now()`) массовое удаление лайков разрешено. Только в памяти: перезапуск закрывает окно. */
    @Volatile
    private var massDeleteAllowedUntil: Long = 0

    /** Идёт применение пришедшего — уведомления хранилищ в это время не свои изменения. */
    @Volatile
    var isApplying: Boolean = false
        private set

    /** Своя правка пришла во время приёма и ещё не сверена (см. [deferLocalChange]). */
    private val missedLocalChange = AtomicBoolean(false)

    /**
     * Позвать, когда приём кончился, а за него успела прийти своя правка хранилища: её уведомление пропущено, нужна сверка.
     * Зовётся под замком движка — только «поставить в очередь», ничего не ждать.
     */
    @Volatile
    var onMissedLocalChange: (() -> Unit)? = null

    /**
     * Уведомление хранилища о правке. Идёт приём — правка запоминается, [onMissedLocalChange] позовут после приёма (true).
     * Приёма нет — false, вызывающий сверяет сам. Приём может кончиться между проверкой и флагом: тогда флаг забирает тот, кто
     * успел первым.
     */
    fun deferLocalChange(): Boolean {
        if (!isApplying) return false
        missedLocalChange.set(true)
        if (isApplying) return true
        return !missedLocalChange.getAndSet(false)
    }

    private fun endApplying(was: Boolean) {
        isApplying = was
        if (!was && missedLocalChange.getAndSet(false)) onMissedLocalChange?.invoke()
    }

    /** Журнал только для чтения. Из другого потока во время обмена — только `pendingCount` движка; полная копия — [journalCopy]. */
    val journal: SyncJournalView get() = state

    val pendingCount: Int get() = locked { state.pendingCount }

    fun journalCopy(): SyncJournal = locked { state.copy() }

    private inline fun <R> locked(block: () -> R): R = synchronized(lock, block)

    /** Как [locked], но поколение журнала должно быть [gen]; нет — [StaleExchange]. */
    private inline fun <R> lockedAt(gen: Int, block: () -> R): R = synchronized(lock) {
        if (closed || gen != generation) throw StaleExchange()
        block()
    }

    /** Поколение для нового обмена; сброшенный движок — [StaleExchange] (звать внутри `try`). */
    private fun currentGeneration(): Int = locked {
        if (closed) throw StaleExchange()
        generation
    }

    private fun loadJournal(): SyncJournal {
        val text = try {
            file?.takeIf { it.isFile }?.readText(Charsets.UTF_8)
        } catch (error: IOException) {
            log.warn("синк: журнал не прочитался: ${error.message}")
            null
        }
        return text?.let { SyncJournal.decode(it) } ?: SyncJournal()
    }

    private val massDeleteWindowIsOpen: Boolean get() = now() < massDeleteAllowedUntil

    /**
     * Человек сам делает массовое действие (очистка Любимых, «Убрать отмеченные» дублей): следующие 10 минут `scan` идёт без
     * защиты от массового удаления, а `push` шлёт `allow_mass_delete`. Звать ДО самого действия.
     */
    fun allowMassDelete() {
        massDeleteAllowedUntil = now() + MASS_DELETE_WINDOW_MS
    }

    /**
     * Сверить хранилища с журналом (своё изменение → новый rev). Вернёт, сколько строк изменилось. Массовое удаление лайков
     * (разом пропало больше полусотни и больше пятой части) не отправляется: похоже на неполную загрузку хранилища, а
     * пропавшие лайки возвращаются в хранилище из журнала. `allowMassDelete` — когда человек сам велел («Отправить на
     * сервер»); то же делает открытое [allowMassDelete].
     */
    fun scan(allowMassDelete: Boolean = false): Int = locked { if (closed) 0 else scanLocked(allowMassDelete) }

    private fun scanLocked(allowMassDelete: Boolean): Int {
        val allow = allowMassDelete || massDeleteWindowIsOpen
        var changed = 0
        for (adapter in adapters) {
            if (!adapter.canScan) continue
            changed += state.drop(adapter.types) { key, value -> adapter.isExpired(key, value) }
            val result = state.reconcile(adapter.snapshot(state), adapter.types, now(), allow)
            changed += result.changed
            if (result.blocked.isNotEmpty()) restoreBlocked(result, adapter)
        }
        if (changed > 0) save()
        return changed
    }

    /**
     * Защита не дала записать удаления: строки остались живыми в журнале, а хранилище их потеряло. Возвращаем их в хранилище
     * тем же путём, что и пришедшие с сервера, но разом ([SyncAdapter.applyBatch]): хранилище и журнал снова совпадают,
     * следующий `scan` «пропажи» не видит — блок разовый, предупреждение одно на событие.
     */
    private fun restoreBlocked(result: SyncJournal.RecordResult, adapter: SyncAdapter) {
        val wasApplying = isApplying
        isApplying = true // это не правка человека — уведомления хранилища не принимать за своё
        try {
            val changes = result.blocked.mapNotNull { key ->
                state.value(key)?.takeIf { it !is JsonNull }?.let { SyncChange(key.type, key.key, it, rev = 0) }
            }
            // одним вызовом: поштучно каждое возвращение — полная запись базы
            val restored = adapter.applyBatch(changes, state)
            if (restored < changes.size) log.warn("синк: из ${changes.size} пропавших строк в хранилище вернулось $restored")
            // как теперь видит хранилище — чтобы следующий scan не принял вернувшееся за своё; не вернулось — не трогаем
            val snapshot = adapter.snapshot(state)
            // человек успел снять лайк, пока возвращали: снимок уже без него — не затираем журнал, scan отправит снятие
            if (!missedLocalChange.get()) for (key in result.blocked) snapshot[key]?.let { state.settle(key, it) }
            for ((type, count) in result.skipped.toSortedMap()) {
                log.warn(
                    "синк: из хранилища разом пропало $count строк $type — удаления не отправлены, " +
                        "вернули $restored из журнала (похоже на неполную загрузку)",
                )
            }
            save()
        } finally {
            endApplying(wasApplying)
        }
    }

    /**
     * «Отправить на сервер» (SPEC §3.10): правда — телефон. Всё своё уходит заново со свежим `client_ts` (настройки побеждают),
     * а что телефон у себя удалил (в журнале `null`), удаляется и на сервере, даже если там его вернули. Строки, которых журнал
     * не знает (пришли после последнего `pull`), и строки, которых телефон хранить не умеет, не трогаются: телефон их просто не
     * видел — поэтому не `POST /sync/replace`. Дальше — обычный обмен пачками.
     */
    suspend fun sendAll(transport: SyncTransport): SyncReport {
        return try {
            sendAllAt(currentGeneration(), transport)
        } catch (_: StaleExchange) {
            SyncReport()
        }
    }

    private suspend fun sendAllAt(gen: Int, transport: SyncTransport): SyncReport {
        lockedAt(gen) { scanLocked(true) }
        val remote = transport.snapshot()
        lockedAt(gen) {
            val gone = mutableListOf<SyncKey>()
            for (change in remote.changes) {
                if (change.value is JsonNull) continue
                val key = SyncKey(change.type, change.key)
                val adapter = adapters.firstOrNull { change.type in it.types } ?: continue
                if (adapter.isExpired(key, change.value)) continue
                if (state.value(key) != JsonNull) continue
                gone += key
            }
            state.republish(adapters.flatMapTo(HashSet()) { it.types }, gone, now())
            save()
        }
        return syncOnceAt(gen, transport, allowMassDelete = true)
    }

    /**
     * «Получить с сервера» (SPEC §3.10): правда — сервер. Своё неотправленное отбрасывается, всё живое с сервера ложится
     * поверх, а чего на сервере нет — удаляется и у телефона. Вернёт, сколько строк применено.
     */
    suspend fun takeAll(transport: SyncTransport): Int {
        return try {
            takeAllAt(currentGeneration(), transport)
        } catch (_: StaleExchange) {
            0
        }
    }

    private suspend fun takeAllAt(gen: Int, transport: SyncTransport): Int {
        // первая страница — до сброса своего неотправленного: не дошла — ничего не потеряно
        var page = transport.snapshotPage(after = 0)
        val (keptPushed, keptPulled) = lockedAt(gen) {
            scan()
            val kept = state.pushedRev to state.pulledRev
            takingFrom = state.pushedRev
            state.markPushed(state.rev) // своё неотправленное — забыто
            kept
        }
        val present = HashSet<SyncKey>()
        var applied = 0
        // курсор pull — rev ПЕРВОЙ страницы: что менялось пока шли страницы, придёт следующим pull (повтор идемпотентен)
        val firstRev = page.rev
        var after = 0L
        try {
            while (true) {
                page.changes.mapTo(present) { SyncKey(it.type, it.key) }
                // Если процесс выгрузят, следующий pull должен увидеть и удаления между страницами.
                applied += applyAt(gen, page.changes, moveCursor = false)
                if (!page.more) break
                if (page.next <= after) throw SyncError.BadPaging
                after = page.next
                page = transport.snapshotPage(after)
            }
            lockedAt(gen) {
                // Страницы могли сдвинуть соседние строки. После сверки удаляем отсутствующие только по полному снимку.
                scan()
                state.markPushed(state.rev)
                val missing = state.rows.filter { (key, row) -> key !in present && row.value !is JsonNull }.keys.sorted()
                    .map { SyncChange(it.type, it.key, JsonNull, rev = 0) }
                applied += applyLockedScan(missing, moveCursor = false)
                state.pulledRev = maxOf(keptPulled, firstRev)
                takingFrom = null
                save()
            }
        } catch (error: Exception) {
            if (error is StaleExchange) throw error
            // оборвалось на странице 2+: неотправленное снова неотправлено, курсор pull — как был. Уже применённые страницы
            // остаются, удаление «чего нет на сервере» не делается — повтор «Получить всё» доводит до конца
            lockedAt(gen) {
                state.restorePushed(keptPushed)
                state.pulledRev = keptPulled
                takingFrom = null
                save()
            }
            throw error
        }
        startBlobFetch(transport)
        return applied
    }

    /** Докачка заглушек после обмена: не держит `syncOnce`, одна за раз. */
    fun startBlobFetch(transport: SyncTransport) {
        locked {
            if (closed || state.blobs.isEmpty() || blobJob?.isActive == true) return
            blobJob = scope.launch { fetchBlobs(transport) }
        }
    }

    /** Дождаться докачки, если она идёт (тесты и выход из приложения). */
    suspend fun awaitBlobFetch() {
        val job = locked { blobJob }
        job?.join()
    }

    /**
     * Скачать ожидающие картинки, проверить sha256 и применить как обычное изменение. Ошибка сети — остаются до следующего
     * обмена; 404 — убираются (на сервере их уже нет). Вернёт, сколько применено.
     */
    suspend fun fetchBlobs(transport: SyncTransport): Int {
        return try {
            fetchBlobsAt(currentGeneration(), transport)
        } catch (_: StaleExchange) {
            0
        }
    }

    private suspend fun fetchBlobsAt(gen: Int, transport: SyncTransport): Int {
        val waiting = lockedAt(gen) {
            blobs.prune(state.blobs.values.mapTo(HashSet()) { it.sha })
            state.blobs.entries.sortedBy { it.key }.map { it.key to it.value }
        }
        var done = 0
        for ((key, ref) in waiting) {
            if (fetchOneBlob(gen, transport, key, ref)) done++
        }
        return done
    }

    /** Одна заглушка; `true` — значение применено. */
    private suspend fun fetchOneBlob(gen: Int, transport: SyncTransport, key: SyncKey, ref: SyncJournal.BlobRef): Boolean {
        if (!isSafeBlobName(ref.sha)) {
            // sha идёт в путь запроса и в имя файла — странный не качаем и не ждём
            log.warn("синк: у ${key.key} странный sha картинки, ожидание снято")
            lockedAt(gen) { dropBlobWait(key, ref) }
            return false
        }
        val data = try {
            blobs.fetch(transport, ref)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // сеть — остаётся до следующего раза, переходим к следующей; 404 — на сервере её уже нет
            if ((error as? ApiError)?.status == BlobDownloader.NOT_FOUND) {
                blobs.discard(ref.sha)
                lockedAt(gen) { dropBlobWait(key, ref) }
            }
            return false
        }
        val stale = lockedAt(gen) { state.blobs[key] != ref }
        if (stale) { // пока качали, пришла новая версия
            blobs.discard(ref.sha)
            return false
        }
        val value = if (sha256Hex(data) == ref.sha) parseBlobValue(data) else null
        if (value == null) {
            blobs.discard(ref.sha) // кусок мог быть битым — в следующий раз заново
            lockedAt(gen) { registerMismatch(key, ref) }
            return false
        }
        blobs.discard(ref.sha)
        lockedAt(gen) { blobMismatch.remove(ref.sha) }
        // apply снимает ожидание сам (rev > 0); своё неотправленное по-прежнему важнее
        applyAt(gen, listOf(SyncChange(key.type, key.key, value, ref.rev)), moveCursor = false)
        return true
    }

    private fun dropBlobWait(key: SyncKey, ref: SyncJournal.BlobRef) {
        if (state.blobs[key] != ref) return
        state.clearBlob(key)
        save()
    }

    private fun registerMismatch(key: SyncKey, ref: SyncJournal.BlobRef) {
        val fails = (blobMismatch[ref.sha] ?: 0) + 1
        blobMismatch[ref.sha] = fails
        if (fails < BLOB_MAX_MISMATCH) return
        log.warn("синк: тело ${key.key} трижды не сошлось по sha256, ожидание снято")
        state.clearBlob(key)
        blobMismatch.remove(ref.sha)
        save()
    }

    fun pendingOps(limit: Int = PUSH_BATCH): PushPlan = locked { state.pendingOps(deviceId, limit) }

    fun markPushed(upto: Long) {
        locked {
            if (closed) return
            state.markPushed(upto)
            save()
        }
    }

    private fun markPushedAt(gen: Int, upto: Long) {
        lockedAt(gen) {
            state.markPushed(upto)
            save()
        }
    }

    /**
     * Применить пришедшее; вернёт, сколько применено. Своё неотправленное важнее — пришедшее пропускается, своё уйдёт
     * следующей отправкой, и сервер решит, кто позже. `moveCursor` — сдвинуть курсор pull по rev пришедшего. Докачка картинок
     * его не двигает: заглушка могла прийти с поздней страницы «Получить всё», а курсор там нарочно стоит на первой.
     */
    fun apply(changes: List<SyncChange>, moveCursor: Boolean = true): Int = locked { if (closed) 0 else applyLockedScan(changes, moveCursor) }

    /** [apply] внутри обмена: сменилось поколение журнала ([reset]) — [StaleExchange], ничего не применено и не записано. */
    private fun applyAt(gen: Int, changes: List<SyncChange>, moveCursor: Boolean = true): Int =
        lockedAt(gen) { applyLockedScan(changes, moveCursor) }

    private fun applyLockedScan(changes: List<SyncChange>, moveCursor: Boolean): Int {
        scanLocked(false) // свежие свои правки — сначала в журнал, чтобы их не затёрло
        isApplying = true
        try {
            return applyLocked(changes, moveCursor)
        } finally {
            endApplying(false)
        }
    }

    private fun applyLocked(changes: List<SyncChange>, moveCursor: Boolean): Int {
        var applied = 0
        val touched = LinkedHashMap<SyncKey, SyncAdapter>()
        for (change in changes.sortedBy { it.rev }) {
            val key = SyncKey(change.type, change.key)
            // новая версия строки снимает старое ожидание картинки (повтор с rev 0 — не новая версия)
            if (change.rev > 0 || change.value is JsonNull) state.clearBlob(key)
            if (state.isPending(key)) {
                if (state.value(key) != change.value && blobRefOf(change) == null) {
                    adapters.firstOrNull { change.type in it.types }?.conflict(change, state)
                }
                continue
            }
            val stub = blobRefOf(change)
            if (stub != null) {
                state.setBlob(key, stub) // значение придёт отдельно (`fetchBlobs`), строку не трогаем
                continue
            }
            val adapter = adapters.firstOrNull { change.type in it.types }
            state.store(key, change.value, foreign = true, now = now())
            if (adapter == null || !adapter.apply(change, state)) continue
            state.store(key, change.value, foreign = false, now = now())
            touched[key] = adapter
            applied++
        }
        for (adapter in adapters) {
            for (key in adapter.finishApply(state).sorted()) {
                if (state.isPending(key)) continue
                state.adopt(key)
                if (key !in touched) applied++
                touched[key] = adapter
            }
        }
        // как теперь видит хранилище — чтобы следующий scan не принял пришедшее за своё
        val snapshots = IdentityHashMap<SyncAdapter, Map<SyncKey, JsonElement>>()
        // человек успел поправить хранилище во время приёма (`deferLocalChange`): снимок уже с его правкой, а settle записал бы её
        // в журнал как «не моё» — снятие лайка не ушло бы на сервер. Строки оставляем как пришли: scan увидит расхождение и
        // отправит их как свои (повторная отправка безвредна)
        for ((key, adapter) in touched) {
            val snapshot = snapshots.getOrPut(adapter) { adapter.snapshot(state) }
            if (missedLocalChange.get()) continue
            state.settle(key, snapshot[key])
        }
        val newest = changes.maxOfOrNull { it.rev }
        if (moveCursor && newest != null && newest > state.pulledRev) state.pulledRev = newest
        save()
        return applied
    }

    /**
     * Пришедшее раньше, чем телефон научился это хранить (лежит в журнале «чужим», например плейлисты ПК до адаптера
     * плейлистов), — применить сейчас: заново с ПК оно не придёт, курсор `pull` уже ушёл дальше.
     */
    fun replayForeign(): Int {
        val changes = locked {
            if (closed) return 0
            state.rows.entries.filter { it.value.foreign && it.value.value !is JsonNull }.sortedBy { it.key }
                .map { SyncChange(it.key.type, it.key.key, it.value.value, rev = 0) }
        }
        if (changes.isEmpty()) return 0
        return apply(changes)
    }

    enum class PendingGroup { Library, Plays }

    val pendingPlays: Int get() = plays?.invoke(locked { state.playsUploadedAt })?.size ?: 0

    /** Явный повтор одной исходящей категории. Курсор приёма и соседняя очередь остаются прежними. */
    suspend fun retry(group: PendingGroup, transport: SyncTransport) {
        val gen = currentGeneration()
        try {
            when (group) {
                PendingGroup.Library -> {
                    lockedAt(gen) { scanLocked(false) }
                    pushPending(gen, transport, false)
                }
                PendingGroup.Plays -> uploadPlays(gen, transport)
            }
        } catch (_: StaleExchange) {
            // Владелец изменился во время запроса.
        }
    }

    /**
     * Один полный обмен. `allowMassDelete` — явное «Отправить на сервер» (или открытое [allowMassDelete]): и сверка с
     * хранилищем, и `push` идут с флагом. Окно читается на каждой пачке отправки, как на ПК: открытое посреди многопачечной
     * отправки действует сразу.
     */
    suspend fun syncOnce(transport: SyncTransport, allowMassDelete: Boolean = false): SyncReport {
        return try {
            syncOnceAt(currentGeneration(), transport, allowMassDelete)
        } catch (_: StaleExchange) {
            SyncReport()
        }
    }

    private suspend fun syncOnceAt(gen: Int, transport: SyncTransport, allowMassDelete: Boolean): SyncReport {
        lockedAt(gen) { scanLocked(allowMassDelete) }
        val pushed = pushPending(gen, transport, allowMassDelete)
        val uploaded = uploadPlays(gen, transport)
        val reply = transport.pull(lockedAt(gen) { state.pulledRev })
        val pulled = applyAt(gen, reply.changes)
        lockedAt(gen) {
            if (reply.rev > state.pulledRev) {
                state.pulledRev = reply.rev
                save()
            }
        }
        startBlobFetch(transport)
        return SyncReport(pushed = pushed, pulled = pulled, plays = uploaded)
    }

    private suspend fun pushPending(gen: Int, transport: SyncTransport, explicit: Boolean): Int {
        var pushed = 0
        while (true) {
            val plan = lockedAt(gen) { state.pendingOps(deviceId, PUSH_BATCH) }
            if (plan.ops.isEmpty()) {
                markPushedAt(gen, plan.upto)
                break
            }
            // тело ≤ 16 КБ: пачка режется по размеру, курсор сдвигается по каждой отправленной части
            val parts = chunks(plan.ops, SyncOp.serializer())
            for ((index, part) in parts.withIndex()) {
                val reply = transport.push(part, explicit || massDeleteWindowIsOpen)
                val applied = reply.applied.toSet()
                // сервер подтверждает каждую операцию; не все — курсор не сдвигаем, повторим позже
                if (part.any { it.opId !in applied }) throw SyncError.Partial(reply.applied.size, part.size)
                pushed += part.size
                val next = parts.getOrNull(index + 1)?.firstOrNull()
                markPushedAt(gen, if (next != null) next.rev - 1 else plan.upto)
            }
            if (plan.ops.size < PUSH_BATCH) break
        }
        return pushed
    }

    private suspend fun uploadPlays(gen: Int, transport: SyncTransport): Int {
        val source = plays ?: return 0
        if (!transport.sendsPlays) return 0
        var uploaded = 0
        while (true) {
            val all = source(lockedAt(gen) { state.playsUploadedAt })
            var batch = chunks(all.take(PLAYS_BATCH), PlayUpload.serializer()).firstOrNull() ?: break
            // курсор — `playedAt` последнего, источник отдаёт строго позже: резать можно только между разными `playedAt`,
            // иначе второе прослушивание с той же меткой потеряется (UNIQUE на сервере повтор не удвоит)
            if (batch.size < all.size && all[batch.size].playedAt == batch[batch.size - 1].playedAt) {
                var cut = batch.size
                while (cut > 0 && all[cut].playedAt == all[cut - 1].playedAt) cut--
                if (cut > 0) batch = batch.take(cut) // иначе вся пачка с одной меткой — шлём как есть
            }
            val last = batch.lastOrNull()?.playedAt ?: break
            transport.plays(batch)
            uploaded += batch.size
            lockedAt(gen) {
                state.playsUploadedAt = maxOf(state.playsUploadedAt, last)
                save()
            }
            if (batch.size == all.size) break
        }
        return uploaded
    }

    /** С кем обмен (`SyncTarget.tag`): сменилась сторона — курсоры с нуля. */
    fun use(target: String) {
        locked {
            if (closed || !state.use(target)) return
            generation++
            takingFrom = null
            save()
        }
    }

    /** Выход из аккаунта: журнал забывается, движок больше ничего не пишет — для следующего входа нужен новый [SyncEngine]. */
    fun reset() {
        locked {
            closed = true // дальше движок мёртв: новый аккаунт — новый движок на том же файле
            generation++ // идущий обмен увидит это под замком и выйдет, ничего не записав
            takingFrom = null
            state.reset()
            save()
        }
    }

    private fun save() {
        val target = file ?: return
        locked {
            try {
                val snapshot = takingFrom?.takeIf { it != state.pushedRev }
                    ?.let { kept -> state.copy().apply { restorePushed(kept) } } ?: state
                writeFileAtomically(target, snapshot.encode().toByteArray(Charsets.UTF_8))
            } catch (error: IOException) {
                log.warn("синк: журнал не записался: ${error.message}") // пишем при следующем шаге, в памяти он цел
            }
        }
    }

    companion object {
        const val PUSH_BATCH = 500
        const val PLAYS_BATCH = 500

        /** Тело одного `push` / `plays` — не больше (после ~16 КБ российские сети рвут соединение, SERVER_DIAG §6). */
        const val PUSH_BYTES = 16 * 1024

        /**
         * Запас на служебную часть тела push в [chunks]: `{"ops":[` (8) + `]}` (2) + `,"allow_mass_delete":true` (25) = 35 байт,
         * остальное — на запятую у первой операции и округление. Меньше 35 нельзя: тело с флагом вылезет за [PUSH_BYTES].
         */
        const val PUSH_ENVELOPE_BYTES = 40

        /** Сколько раз тело не сошлось по sha256, прежде чем ожидание снимается. */
        const val BLOB_MAX_MISMATCH = 3

        /** Окно после явного массового действия (мс) — как на сервере: 10 минут. */
        const val MASS_DELETE_WINDOW_MS: Long = 10 * 60 * 1000

        /** Разбить на пачки с телом ≤ `maxBytes` (обёртка `{"ops":[…]}` — в счёте). Одна большая операция уходит одна. */
        fun <T> chunks(items: List<T>, serializer: KSerializer<T>, maxBytes: Int = PUSH_BYTES): List<List<T>> {
            val result = mutableListOf<List<T>>()
            var current = mutableListOf<T>()
            var size = PUSH_ENVELOPE_BYTES
            for (item in items) {
                val bytes = SonarJson.encodeToString(serializer, item).toByteArray(Charsets.UTF_8).size
                if (current.isNotEmpty() && size + bytes + 1 > maxBytes) {
                    result += current
                    current = mutableListOf()
                    size = PUSH_ENVELOPE_BYTES
                }
                current += item
                size += bytes + 1
            }
            if (current.isNotEmpty()) result += current
            return result
        }
    }
}
