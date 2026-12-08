package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.Journal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.util.concurrent.atomic.AtomicInteger

// Текст текущего трека — порт `ios/Sonar/Core/Lyrics/LyricsStore.swift` (на ПК — `windows/src/lyrics/lyrics.svelte.ts`):
// память на ~100 треков → кэш на телефоне (`LyricsCache`) → поиск (`ServerFirstLyrics`: свой текст Sonar → lrclib →
// Genius), предзагрузка следующего, сдвиг синхронизации на трек. Не перенесено (шаги A5 дальше): аннотации Genius, перевод,
// транслитерация, настройки вида. Скачанные треки (`pin` / `unpin`, A7) — текст рядом, в `Downloads/lyrics`.

/** Что показывать на экране текста. */
sealed interface LyricsState {
    /** Трека нет или экран закрыт. */
    data object Idle : LyricsState

    data object Loading : LyricsState

    data class Found(val lyrics: Lyrics) : LyricsState

    /** Текста нигде нет — пустое состояние без тостов (LYRICS.md §7). */
    data object NotFound : LyricsState

    /** Сеть не ответила: ничего не кэшировано, следующая загрузка снова пойдёт в сеть. UI показывает как «Текст не найден». */
    data object Failed : LyricsState
}

/** Сдвиги синхронизации по трекам, ref → мс (как `track_prefs.lyrics_offset_ms`; 0 — записи нет). */
class LyricsOffsets(initial: Map<String, Int>, private val persist: (Map<String, Int>) -> Unit) {
    private val lock = Any()
    private val flow = MutableStateFlow(initial)

    val values: StateFlow<Map<String, Int>> = flow.asStateFlow()

    fun set(ref: String, ms: Int) {
        synchronized(lock) {
            val next = if (ms == 0) flow.value - ref else flow.value + (ref to ms)
            if (next == flow.value) return
            flow.value = next
            persist(next)
        }
    }

    companion object {
        /** Файл настроек `lyrics` и ключ — как у iOS (`lyrics-offsets`). */
        const val PREFS_NAME = "lyrics"
        const val PREFS_KEY = "lyrics-offsets"

        private val serializer = MapSerializer(String.serializer(), Int.serializer())

        fun load(json: String?): Map<String, Int> {
            if (json.isNullOrEmpty()) return emptyMap()
            return try {
                SonarJson.decodeFromString(serializer, json)
            } catch (_: SerializationException) {
                emptyMap()
            } catch (_: IllegalArgumentException) {
                emptyMap()
            }
        }

        fun save(offsets: Map<String, Int>): String = SonarJson.encodeToString(serializer, offsets)
    }
}

class LyricsStore(
    private val provider: LyricsProviding,
    private val cache: LyricsCache,
    private val offsetStore: LyricsOffsets,
    private val scope: CoroutineScope,
    private val isLiked: (String) -> Boolean = { false },
    private val offline: () -> Boolean = { OfflineFlag.isOn },
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val journal: Journal = Journal.None,
    /** Тексты скачанных треков (`Downloads/lyrics`, вне `cacheDir`): `prune` их не трогает. `null` — не хранить. */
    private val pinned: LyricsCache? = null,
) {
    private val stateFlow = MutableStateFlow<LyricsState>(LyricsState.Idle)
    private val trackRefFlow = MutableStateFlow<String?>(null)

    /** Текст для [trackRef]. */
    val state: StateFlow<LyricsState> = stateFlow.asStateFlow()

    val trackRef: StateFlow<String?> = trackRefFlow.asStateFlow()

    /** Сдвиги синхронизации по трекам, ref → мс. */
    val offsets: StateFlow<Map<String, Int>> get() = offsetStore.values

    /** Сбой одного поиска не должен отменять общий scope приложения: ошибку получает тот, кто ждёт `await`. */
    private val work = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    private class Slot(val lyrics: Lyrics?)

    private val lock = Any()

    /** ref → текст (`null` внутри — «не найдено»), давно не нужные — в начале. */
    private val memory = object : LinkedHashMap<String, Slot>(MEMORY_MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Slot>): Boolean = size > MEMORY_MAX
    }
    private val inflight = mutableMapOf<String, Deferred<Lyrics?>>()

    /** ref → когда сверяли текст из кэша со своим текстом на сервере (раз в `LyricsServer.RECHECK_MS`). */
    private val ownChecked = mutableMapOf<String, Long>()

    /** Растёт при каждой смене трека — устаревшие ответы не применяются. */
    private val generation = AtomicInteger()

    // MARK: текст

    /**
     * Текст трека: память → кэш → сеть. Повторный вызов для того же трека — без запроса. Вернулся, когда текст показан или
     * ясно, что его нет; смена трека посреди загрузки старый текст не показывает. После сетевого сбоя ([LyricsState.Failed])
     * повторный вызов пробует снова.
     */
    suspend fun load(track: Track) {
        val current = state.value
        if (track.ref == trackRef.value && (current is LyricsState.Found || current == LyricsState.Loading || current == LyricsState.NotFound)) {
            return
        }
        show(track)
    }

    /** «Найти заново»: мимо памяти и кэша. */
    suspend fun reload(track: Track) {
        withContext(io) { cache.remove(track.ref) }
        val running = synchronized(lock) {
            memory.remove(track.ref)
            inflight.remove(track.ref)
        }
        running?.cancel()
        provider.recheck(track.ref)
        show(track)
    }

    /** Подгрузить текст заранее (следующий трек очереди) — в память и кэш, на экран не выводится. */
    suspend fun preload(track: Track) {
        if (synchronized(lock) { memory.containsKey(track.ref) }) return
        try {
            fetch(track)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // предзагрузка необязательна: сеть не ответила — загрузим, когда трек дойдёт
        }
    }

    /** Экран текста закрыт и трека нет — забыть текущий. */
    fun reset() {
        generation.incrementAndGet()
        trackRefFlow.value = null
        stateFlow.value = LyricsState.Idle
    }

    /** Удалить из кэша старое (при старте приложения, на IO). В офлайне кэш не чистим: новый текст без сети не найти. */
    fun prune(): Int = if (offline()) 0 else cache.prune(clock(), isLiked)

    private suspend fun show(track: Track) {
        val token = generation.incrementAndGet()
        trackRefFlow.value = track.ref
        stateFlow.value = LyricsState.Loading
        val found = try {
            fetch(track)
        } catch (cancel: CancellationException) {
            // вызвавший ушёл, а поиск мы не доводили: не оставляем вечный «Loading» (если трек ещё наш)
            if (token == generation.get()) stateFlow.value = LyricsState.Idle
            throw cancel
        } catch (error: Exception) {
            // сеть не ответила — тихо «Текст не найден» (не кэшируется, в следующий раз — снова в сеть)
            if (token == generation.get()) {
                journal.note("тексты: поиск не удался — ${error.javaClass.simpleName}")
                stateFlow.value = LyricsState.Failed
            }
            return
        }
        if (token != generation.get()) return
        stateFlow.value = if (found == null || found.lines.isEmpty()) LyricsState.NotFound else LyricsState.Found(found)
    }

    /** Память → кэш → сеть (одновременные запросы одного трека — один поиск). */
    private suspend fun fetch(track: Track): Lyrics? {
        val ref = track.ref
        synchronized(lock) { memory[ref] }?.let { hit ->
            hit.lyrics?.let { recheckOwn(track, it) }
            return hit.lyrics
        }
        val entry = withContext(io) { cache.lookup(ref, clock()) }
        if (entry != null) {
            val lyrics = (entry as? LyricsCache.Cached.Text)?.lyrics
            remember(ref, lyrics)
            lyrics?.let { recheckOwn(track, it) }
            return lyrics
        }
        // скачанный трек: текст рядом; без сети годится и «не найдено» любой давности
        val offlineNow = offline()
        val saved = pinned?.let { withContext(io) { it.get(ref, clock()) } }
        if (saved != null && (saved.lyrics != null || offlineNow)) {
            remember(ref, saved.lyrics)
            return saved.lyrics
        }
        // без сети годится и «не найдено» любой давности
        if (offlineNow) {
            val old = withContext(io) { cache.get(ref, clock()) }
            if (old != null) {
                remember(ref, old.lyrics)
                return old.lyrics
            }
        }
        return awaitSearch(track)
    }

    private suspend fun awaitSearch(track: Track): Lyrics? {
        val ref = track.ref
        val query = LyricsQuery.of(track)
        val job = synchronized(lock) {
            inflight[ref] ?: work.async(io, start = CoroutineStart.LAZY) {
                val found = provider.find(query)
                val saved = found?.takeIf { it.lines.isNotEmpty() }
                cache.put(ref, saved, clock())
                if (pinned?.file(ref)?.exists() == true) pinned.put(ref, saved, clock())
                remember(ref, saved)
                saved
            }.also { created ->
                inflight[ref] = created
                created.invokeOnCompletion {
                    synchronized(lock) { if (inflight[ref] === created) inflight.remove(ref) }
                }
            }
        }
        job.start()
        return try {
            job.await()
        } catch (cancel: CancellationException) {
            // отменили не нас, а общий поиск («Найти заново») — это не отмена вызвавшего
            currentCoroutineContext().ensureActive()
            throw LyricsSourceError(0, "поиск отменён")
        }
    }

    /**
     * Трек скачан — текст рядом с ним. Текста нет — пустая запись: найдётся позже — поиск её обновит. Сеть упала — ничего
     * не пишем.
     */
    suspend fun pin(track: Track) {
        val store = pinned ?: return
        val found = try {
            fetch(track)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return
        }
        withContext(io) { store.put(track.ref, found, clock()) }
    }

    /** Скачанный трек удалён. */
    fun unpin(ref: String) {
        pinned?.remove(ref)
    }

    /** Свой текст могли добавить, поменять или снять в админке (PACK_1 §5): кэш показываем сразу, сверяем фоном. */
    private fun recheckOwn(track: Track, cached: Lyrics) {
        val ref = track.ref
        val now = clock()
        if (offline()) return
        synchronized(lock) {
            if (!LyricsServer.recheckDue(ownChecked[ref], now)) return
            ownChecked[ref] = now
        }
        val query = LyricsQuery.of(track)
        work.launch(io) {
            val fresh = try {
                provider.recheckOwn(query, cached)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            } ?: return@launch
            val saved = fresh.takeIf { it.lines.isNotEmpty() }
            cache.put(ref, saved, clock())
            remember(ref, saved)
            if (trackRefFlow.value == ref && saved != null) stateFlow.value = LyricsState.Found(saved)
        }
    }

    private fun remember(ref: String, lyrics: Lyrics?) {
        synchronized(lock) { memory[ref] = Slot(lyrics) }
    }

    // MARK: сдвиг синхронизации (LYRICS.md §5)

    /** Сдвиг текста трека, секунды (−15…+15). Прибавляется к позиции до поиска строки и слова. */
    fun offset(ref: String): Double = LyricsClock.offsetFromMs(offsets.value[ref])

    /** 0 — запись удаляется. */
    fun setOffset(seconds: Double, ref: String) {
        offsetStore.set(ref, LyricsClock.offsetToMs(seconds))
    }

    companion object {
        /** Сколько текстов держим в памяти. */
        const val MEMORY_MAX = 100
    }
}
