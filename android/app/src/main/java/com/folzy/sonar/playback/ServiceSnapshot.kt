package com.folzy.sonar.playback

import android.util.Log
import com.folzy.sonar.core.model.Track
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// Снимок очереди со стороны сервиса (docs/RELIABILITY_7.md п.7): когда писать, как поднять при запуске, что делать при выходе
// из аккаунта. Правила — чистые, в `PlaybackSnapshot.kt` (`SnapshotPacer`, `QueueRestore`); файлы — `PlaybackSnapshotStore`.
// Порт `saveSnapshot` / `restore` iPhone (`PlaybackEngine.swift`) и `windows/src/player/snapshot.ts`. Сервис зовёт с главного
// потока, диск и кодирование — на одном фоновом потоке, поэтому записи идут по порядку.
//
// Восстановление идёт на паузе, без записи прослушивания и без «играет» на сервер: очередь только встаёт на место, поток
// трека разрешится, когда человек нажмёт ▶ (`PlaybackService.toggle` откроет трек с сохранённой секунды).

/**
 * Можно ли ставить прочитанный снимок. Чтение идёт на фоне, пока сервис ещё не принимает команды (`forgetQueue` и смена
 * аккаунта мимо него): ставим, только если аккаунт и «поколение» те же, что при чтении, а человек ничего не запустил.
 */
internal object RestoreGate {
    fun canApply(readFor: String?, current: String?, startGeneration: Int, generation: Int, idleAndEmpty: Boolean): Boolean =
        readFor != null && readFor == current && startGeneration == generation && idleAndEmpty
}

/** Что `ServiceSnapshot` берёт у сервиса. */
internal interface SnapshotHost {
    val tracks: List<Track>
    val origins: QueueOrigins get() = QueueOrigins()
    val order: List<Int>
    val pos: Int
    val shuffle: Boolean
    val ownRepeat: RepeatMode
    val context: String?
    val snapshotAllowed: Boolean
    val snapshotOwner: String? get() = null
    val wantsToPlay: Boolean

    fun snapshotPositionMs(): Long

    /** Очередь пуста, плеер не занят: можно ставить восстановленную. */
    val isIdleAndEmpty: Boolean

    fun applyRestored(queue: RestoredQueue, exit: PlaybackExit)

    fun clearQueueForSignOut()
}

internal class ServiceSnapshot(
    private val host: SnapshotHost,
    private val store: PlaybackSnapshotStore,
    private val main: CoroutineScope,
    private val account: () -> String,
    private val mode: () -> RestoreMode,
    private val isLocal: (String) -> Boolean,
    private val offline: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val warn: (String) -> Unit = { Log.w(TAG, it) },
    private val previousExit: (Long) -> PlaybackExit = { PlaybackExit.Unknown },
    private val awaitLocalIndexes: suspend () -> Unit = {},
) {
    private class Pending(
        val generation: Int,
        val account: String,
        val savedAt: Long,
        val tracks: List<Track>,
        val order: List<Int>,
        val pos: Int,
        val positionMs: Long,
        val shuffle: Boolean,
        val repeat: RepeatMode,
        val context: String?,
        val origins: QueueOrigins,
        val visibility: Long,
    )

    private val pacer = SnapshotPacer()
    @Volatile private var closed = false
    private val latest = AtomicReference<Pending?>(null)

    /** Растёт при выходе из аккаунта: записи прежнего аккаунта, ещё не дошедшие до диска, отбрасываются. */
    @Volatile
    private var generation = 0

    /** Сервис дёргает на каждое `publish()`: пишет, если очередь поменялась или пришёл срок позиции. */
    fun onPublish() = write(force = false)

    /** Перемотка, уход в фон, закрытие задачи: писать сейчас. */
    fun flush() = write(force = true)

    private fun write(force: Boolean) {
        val visibility = privateListening.mark() ?: return
        if (!host.snapshotAllowed) return
        if (mode() == RestoreMode.NONE) return
        val tracks = host.tracks
        val order = host.order
        if (order.isEmpty()) return
        val playing = host.wantsToPlay
        val key = SnapshotPacer.Key(tracks, order, host.pos, host.shuffle, host.ownRepeat, host.context, playing)
        val at = now()
        if (!pacer.due(key, playing, at, force)) return
        submit(
            Pending(
                generation, host.snapshotOwner ?: account(), at, tracks, order, host.pos, host.snapshotPositionMs(),
                host.shuffle, host.ownRepeat, host.context, host.origins, visibility,
            ),
        )
    }

    private fun submit(job: Pending) {
        latest.set(job)
        val owner = job.generation
        onIo {
            // Старый вызов не должен забрать заявку нового аккаунта до чтения его текущего номера.
            val pending = latest.get() ?: return@onIo
            if (owner != generation || owner != pending.generation || !latest.compareAndSet(pending, null)) return@onIo
            val seq = pacer.nextSeq(pending.savedAt)
            val snapshot = PlaybackSnapshot.build(
                pending.account, seq, pending.savedAt, pending.tracks, pending.order, pending.pos,
                pending.positionMs, pending.shuffle, pending.repeat, pending.context, origins = pending.origins,
            ) ?: return@onIo
            val body = PlaybackSnapshot.encode(snapshot)
            if (owner != generation || !privateListening.publicSince(pending.visibility)) return@onIo
            if (!store.save(pending.account, seq, body)) {
                // номер запоздал (часы откатились или записал другой запуск): следующий — больше лежащего
                store.currentSeq(pending.account)?.let(pacer::seed)
            }
        }
    }

    /** Поставить задачу на поток записи; `false` — поток закрыт (сервис закрывается). */
    private fun onIo(task: () -> Unit): Boolean {
        if (closed) return false
        store.enqueue {
            try {
                task()
            } catch (e: Exception) {
                warn("снимок очереди: ${e.javaClass.simpleName}")
            }
        }
        return true
    }

    /**
     * Запуск сервиса: поднять очередь из снимка (`general.restore`). Диск читает фоновый поток, очередь ставится на главном.
     * Человек успел запустить своё — снимок не трогает очередь. После — счётчик попыток с нуля (`restored`).
     * [onDone] зовётся на главном потоке ровно один раз — после того, как очередь поставлена или стало ясно, что ставить нечего
     * (в том числе при сбое диска): сервис выполняет ждущие команды только после этого, и восстановление не обгоняет первое
     * действие человека (`RestoreLaunch`).
     */
    fun restoreAtStart(onDone: () -> Unit = {}) {
        val restoreMode = mode()
        val startGeneration = generation
        // Пока очередь читается с диска, сервис ещё не подключён к командам выхода.
        val owner = PlaybackCommands.accountGeneration
        fun current() = !closed && owner == PlaybackCommands.accountGeneration && startGeneration == generation
        val queued = onIo {
            var id: String? = null
            var snapshot: PlaybackSnapshot? = null
            var exit = PlaybackExit.Unknown
            try {
                // Чтение само меняет счётчик или стирает снимок в режиме «Ничего».
                // Смена входа возможна и пока задача ждёт диск, и во время чтения id.
                if (current()) {
                    id = account()
                    if (current()) snapshot = readForRestore(id, restoreMode)
                    if (current() && snapshot != null) {
                        // Ошибка системной истории не должна помешать восстановлению самой очереди.
                        exit = try { previousExit(snapshot.savedAt) } catch (_: RuntimeException) { PlaybackExit.Unknown }
                    }
                }
            } catch (e: Exception) {
                // аккаунт не определился (хранилище сессии) или диск не прочитался — очереди нет, но команды ждать не должны
                warn("снимок очереди: чтение не удалось (${e.javaClass.simpleName})")
            } finally {
                val readFor = id
                val picked = snapshot
                main.launch {
                    try {
                        fun canApply() = current() &&
                            RestoreGate.canApply(readFor, safeAccount(), startGeneration, generation, host.isIdleAndEmpty) && current()
                        if (picked != null && canApply()) {
                            // При холодном запуске пустой индекс ещё не означает, что трек недоступен.
                            // Только в офлайне ждём чтение до фильтра. За это время могли сменить
                            // профиль или выбрать другую очередь — право восстановить проверяем заново.
                            val ready = try {
                                if (offline()) awaitLocalIndexes()
                                true
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (error: Exception) {
                                warn("снимок очереди: индекс не прочитан (${error.javaClass.simpleName})")
                                false
                            }
                            if (ready && canApply()) apply(picked, restoreMode, exit)
                        }
                        // onDone может тут же закрыть сервис. Ставим сброс в очередь до передачи
                        // управления, иначе следующий запуск примет штатный выход за аварию.
                        if (picked != null && readFor != null && current()) onIo { store.restored(readFor) }
                    } finally {
                        onDone()
                    }
                }
            }
        }
        // поток записи закрыт — команды всё равно не должны ждать вечно
        if (!queued) main.launch { onDone() }
    }

    /** Аккаунт сейчас; не определился — null (очередь тогда не ставим, [RestoreGate]). */
    private fun safeAccount(): String? =
        try {
            account()
        } catch (e: Exception) {
            warn("снимок очереди: аккаунт не определился (${e.javaClass.simpleName})")
            null
        }

    /** Снимок для подъёма; режим «Ничего» — чистит файлы и возвращает null. Фоновый поток. */
    private fun readForRestore(id: String, restoreMode: RestoreMode): PlaybackSnapshot? {
        if (restoreMode == RestoreMode.NONE) {
            store.clear(id)
            return null
        }
        val load = store.load(id)
        load.curSeq?.let(pacer::seed)
        val picked = PlaybackSnapshot.pick(load, id)
        picked.snapshot?.seq?.let(pacer::seed)
        if (picked.clear) store.clear(id)
        if (picked.snapshot == null) store.restored(id)
        return picked.snapshot
    }

    private fun apply(snapshot: PlaybackSnapshot, restoreMode: RestoreMode, exit: PlaybackExit) {
        val offlineNow = offline()
        // Общий только факт наличия файла. Доступность и источник сохраняются у каждой строки.
        val local = HashMap<String, Boolean>()
        val queue = QueueRestore.plan(snapshot, restoreMode, pruneUnavailable = offlineNow) { track ->
            track.available && (!offlineNow || local.getOrPut(track.ref) { isLocal(track.ref) })
        } ?: return
        host.applyRestored(queue, exit)
        // то, что только что подняли, заново не пишем: пишем со следующей перемены
        pacer.adopt(
            SnapshotPacer.Key(host.tracks, host.order, host.pos, host.shuffle, host.ownRepeat, host.context, playing = false),
            now(),
        )
    }

    /**
     * Вход из «без аккаунта» ([previous] — его ключ): очередь остаётся и дальше пишется под id нового пользователя. Снимок
     * [previous] стираем (иначе он достался бы следующему «без входа»), номер берём из того, что уже лежит у нового аккаунта, и
     * пишем очередь сразу. Порт `resumeWriter(clearPrev)` Windows и `switchAccount(erase: .account(prev))` iPhone.
     */
    fun adoptFrom(previous: String) {
        val id = safeAccount() ?: return
        if (id == previous) return
        generation += 1
        latest.set(null)
        pacer.forget()
        val transfer = mode() != RestoreMode.NONE && previous == PlaybackService.LOCAL_ACCOUNT
        onIo {
            if (transfer) store.adoptLocal(id) else store.clear(previous)
            store.currentSeq(id)?.let(pacer::seed)
        }
        // Захватываем состояние на главном потоке. Номер выдаст поток записи после seed.
        flush()
    }

    /** Выход из аккаунта: очередь в памяти и все снимки — прочь, запоздалые записи старого аккаунта — отбрасываются. */
    fun forgetForSignOut() {
        generation += 1
        latest.set(null)
        pacer.forget()
        host.clearQueueForSignOut()
        // после всех записей, что уже стоят на потоке
        onIo { store.clearAll() }
    }

    /** Сервис закрывается: поставленные записи дойдут до диска, новых не будет. */
    fun close() {
        closed = true
    }

    private companion object {
        const val TAG = "SonarSnapshot"
    }
}
