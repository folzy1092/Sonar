package com.folzy.sonar.core.flags

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

// Дистанционное отключение функций (docs/RELIABILITY_7.md п. 6): хранение последнего принятого документа, правило ревизий,
// обновление и расписание. Подпись проверяет ключ решений (`SignedUpdateVerifier.verifiedDecisionBody`), формат — `FeatureFlags`.
// Порт `windows/src-tauri/src/remote_flags.rs` + `windows/src/lib/remote-flags.svelte.ts` ↔ iOS `Core/RemoteFlags`.
// **Менять во всех местах.**
//
// Правило ревизий: принимаем документ, если подпись и формат верны и пара (revision, issued_at) не младше уже виденной;
// младшую не принимаем никогда. «Виденная» — максимум из отметки (`remote-flags.mark`, отдельный файл рядом с токеном: переживает
// порчу токена и перезапуск), сохранённого токена и принятого в этом процессе. Порча токена — флагов нет, а отметка держит младшие;
// нет или испорчена отметка — берём из валидного токена и восстанавливаем её. Нет ключей — флаги не действуют никогда и в сеть
// за ними не ходим. Просрочка (`expires_at`) ревизию не стирает, но функцию возвращает.
// Запросы — при запуске и не чаще раза в 30 минут; в офлайн-режиме не уходит ни одного.

/** Где лежит последний принятый токен. */
internal interface FlagsStorage {
    /** Нет файла или он нечитаем — `null`. */
    fun read(): String?

    /** Атомарно; сбой записи — [IOException]. */
    fun write(token: String)

    /** Отметка наибольшей принятой пары (`<revision> <issued_at>`); нет файла или он нечитаем — `null`. */
    fun readMark(): String?

    /** Атомарно; сбой записи — [IOException]. */
    fun writeMark(text: String)
}

internal class FileFlagsStorage(private val file: File) : FlagsStorage {
    private val markFile = File(file.parentFile, MARK_NAME)

    override fun read(): String? = readTrimmed(file)

    override fun write(token: String) = writeAtomic(file, token)

    override fun readMark(): String? = readTrimmed(markFile)

    override fun writeMark(text: String) = writeAtomic(markFile, text)

    private fun readTrimmed(target: File): String? = try {
        target.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    /** Временный файл и переименование: оборванная запись не оставит полфайла. */
    private fun writeAtomic(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            tmp.writeText(text, Charsets.UTF_8)
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (error: IOException) {
            tmp.delete()
            throw error
        }
    }

    companion object {
        const val NAME = "remote-flags.jws"
        const val MARK_NAME = "remote-flags.mark"

        fun inside(filesDir: File): FileFlagsStorage = FileFlagsStorage(File(File(filesDir, "flags"), NAME))
    }
}

class RemoteFlags internal constructor(
    private val storage: FlagsStorage,
    /** Проверка подписи ключом решений: токен и тип → данные; `null` вместо функции — ключей нет, флаги не действуют. */
    private val verify: (() -> ((String, String) -> String)?),
    /** Поле `feature_flags` ответа `GET /config`; `null` — сервер его не прислал. Сеть и сторож офлайна — на вызывающем. */
    private val fetch: suspend () -> String?,
    private val offline: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    private val lock = Any()
    private val state = MutableStateFlow<FeatureFlagsDocument?>(null)
    private val tickFlow = MutableStateFlow(0)

    /** Виденная за процесс пара: растёт от отметки, файла и принятого, не убывает. */
    private var seen: FlagsStamp? = null
    private var lastAttempt: Long? = null
    private var refreshing = false

    /** Растёт при смене документа и когда наступает `until` / `expires_at`: экран перечитывает [isOff]. */
    val tick: StateFlow<Int> = tickFlow.asStateFlow()

    /** Ревизия действующего документа (тесты). */
    internal val revision: Long? get() = state.value?.revision

    /** Функция выключена дистанционно сейчас. Настройку пользователя не трогает: только ограничивает доступное. */
    fun isOff(name: String, nowMs: Long = now()): Boolean = state.value?.isOff(name, nowMs) == true

    /** Сохранённое без сети; порча, чужая подпись или формат — как будто документа нет. */
    internal fun load() {
        synchronized(lock) { publish(current()) }
    }

    /**
     * Запрос не чаще раза в 30 минут (кроме первого), не параллельно, никогда в офлайне и никогда без ключей решений. Сбой
     * сети состояние не меняет; плохой документ отвергается молча. Возвращает, ходили ли в сеть.
     */
    internal suspend fun refresh(): Boolean {
        if (offline() || keys() == null) return false
        val started = now()
        synchronized(lock) {
            val last = lastAttempt
            if (refreshing || (last != null && started >= last && started - last < REFRESH_EVERY_MS)) return false
            refreshing = true
            lastAttempt = started
        }
        try {
            val token = try {
                fetch()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                log("флаги функций: не обновились (${error.javaClass.simpleName})")
                return true
            }
            // офлайн включили, пока шёл запрос: ответ не применяем
            if (offline()) return true
            synchronized(lock) {
                applyAnswer(token)
            }
        } finally {
            synchronized(lock) { refreshing = false }
        }
        return true
    }

    /** Один раз за запуск: сохранённое, затем запросы (при выходе из офлайна и раз в 30 минут), таймер сроков. */
    fun start(scope: CoroutineScope, onlineChanges: Flow<Boolean>) {
        load()
        scope.launch {
            onlineChanges.collect { online -> if (online) safeRefresh() }
        }
        scope.launch {
            while (true) {
                delay(untilNextRefreshMs())
                safeRefresh()
            }
        }
        scope.launch { watchDeadlines() }
    }

    /** Через сколько мс пора спрашивать снова: от момента последней попытки, не меньше [MIN_WAIT_MS] (офлайн и сбой не крутят цикл). */
    internal fun untilNextRefreshMs(): Long {
        val last = synchronized(lock) { lastAttempt } ?: return MIN_WAIT_MS
        return (REFRESH_EVERY_MS - (now() - last)).coerceIn(MIN_WAIT_MS, REFRESH_EVERY_MS)
    }

    private suspend fun safeRefresh() {
        try {
            refresh()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            log("флаги функций: сбой обновления (${error.javaClass.simpleName})")
        }
    }

    /** Один таймер на ближайший срок: сработал — экран перечитывает функции и ставится следующий. */
    private suspend fun watchDeadlines() {
        state.collectLatest { document ->
            var at = document?.nextChange(now())
            while (at != null) {
                delay((at - now()).coerceIn(1, MAX_DELAY_MS))
                tickFlow.value += 1
                at = document?.nextChange(now())
            }
        }
    }

    // MARK: - внутри (под lock)

    /** `null` — сервер не прислал поле (журнал пуст или нет ключа): документа нет, остаётся сохранённое. */
    private fun applyAnswer(token: String?) {
        if (token == null) return publish(current())
        try {
            publish(accept(token))
        } catch (error: FeatureFlagsException) {
            log("флаги функций: документ отклонён")
        } catch (error: StaleException) {
            publish(current())
        }
    }

    private class StaleException : RuntimeException()

    private fun keys(): ((String, String) -> String)? = try {
        verify()
    } catch (error: Exception) {
        log("флаги функций: ключи не разобраны")
        null
    }

    private fun parse(token: String): FeatureFlagsDocument {
        val check = keys() ?: throw FeatureFlagsException("Нет ключей решений")
        val body = try {
            check(token, FeatureFlags.TYPE)
        } catch (error: IllegalArgumentException) {
            throw FeatureFlagsException("Неверная подпись флагов функций")
        }
        return FeatureFlags.parse(body)
    }

    private fun readSaved(): FeatureFlagsDocument? {
        val token = storage.read() ?: return null
        return try {
            parse(token)
        } catch (_: FeatureFlagsException) {
            null
        }
    }

    /** Наибольшая принятая пара из отметки; нет файла или порча — как будто её нет. */
    private fun readMark(): FlagsStamp? {
        val text = storage.readMark() ?: return null
        val parts = text.split(' ')
        if (parts.size != 2) return null
        val revision = parts[0].toLongOrNull() ?: return null
        val issuedAt = parts[1].toLongOrNull() ?: return null
        if (revision !in 1..MAX_SAFE_INTEGER || issuedAt !in 1..MAX_SAFE_INTEGER) return null
        return FlagsStamp(revision, issuedAt)
    }

    private fun writeMark(stamp: FlagsStamp) {
        try {
            storage.writeMark("${stamp.revision} ${stamp.issuedAt}")
        } catch (error: IOException) {
            log("флаги функций: отметка ревизии не сохранена")
        }
    }

    /**
     * Самая младшая допустимая пара: максимум из отметки, сохранённого токена и виденного в этом процессе. Если токен или
     * процесс знают больше отметки — отметка подтягивается.
     */
    private fun floor(saved: FeatureFlagsDocument?): FlagsStamp? {
        val mark = readMark()
        seen = listOfNotNull(seen, mark, saved?.stamp).maxOrNull()
        val top = seen
        if (top != null && (mark == null || top > mark)) writeMark(top)
        return seen
    }

    /** Действующий документ из файла (и подъём `seen` и отметки). */
    private fun current(): FeatureFlagsDocument? {
        if (keys() == null) return null
        return readSaved().also { floor(it) }
    }

    private fun accept(token: String): FeatureFlagsDocument {
        val document = parse(token)
        val floor = floor(readSaved())
        if (floor != null && floor > document.stamp) throw StaleException()
        // отметка раньше токена: оборвётся запись между ними — младшую всё равно не пустим
        writeMark(document.stamp)
        try {
            storage.write(token)
        } catch (error: IOException) {
            // действует и без файла: до перезапуска, а `seen` с отметкой не дадут принять младшую
            log("флаги функций: документ не сохранён")
        }
        seen = document.stamp
        return document
    }

    private fun publish(document: FeatureFlagsDocument?) {
        state.value = document
        tickFlow.value += 1
    }

    companion object {
        /** Не чаще одного запроса за это время (кроме первого после запуска). */
        const val REFRESH_EVERY_MS = 30 * 60_000L

        /** Не короче этого ожидание между проверками расписания. */
        const val MIN_WAIT_MS = 60_000L
    }
}

private const val MAX_DELAY_MS = 24L * 60 * 60_000
private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
