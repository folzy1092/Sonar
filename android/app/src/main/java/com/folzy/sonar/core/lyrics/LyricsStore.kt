package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.blend.BlendVocalCues
import com.folzy.sonar.core.blend.BlendVocalSnapshot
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

// Текст текущего трека — порт `ios/Sonar/Core/Lyrics/LyricsStore.swift` (на ПК — `windows/src/lyrics/lyrics.svelte.ts`):
// память на ~100 треков → кэш на телефоне (`LyricsCache`) → поиск (`ServerFirstLyrics`: свой текст Sonar → lrclib →
// Genius), предзагрузка следующего, сдвиг синхронизации на трек. Не перенесено (шаги A5 дальше): аннотации Genius, перевод,
// транслитерация, настройки вида. Скачанные треки (`pin` / `unpin`, A7) — текст рядом, в `Downloads/lyrics`.

/** Что показывать на экране текста. */
sealed interface LyricsState {
    /** Трека нет или экран закрыт. */
    data object Idle : LyricsState

    data object Loading : LyricsState

    data class Found(val lyrics: Lyrics, val original: Lyrics = lyrics) : LyricsState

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
    private val accountID: () -> String? = { null },
    private val readDrift: (String) -> LyricsDrift? = { null },
    internal val displayRules: suspend () -> LyricsRuleSet = { LyricsRuleSet() },
    private val editions: LyricEditions? = null,
    private val writeDrift: (String, LyricsDrift?) -> Unit = { _, _ -> },
) {
    private val stateFlow = MutableStateFlow<LyricsState>(LyricsState.Idle)
    private val trackRefFlow = MutableStateFlow<String?>(null)

    /** Только локальные оригиналы для волны; не запускаем поиск и не продлеваем срок хранения. */
    suspend fun waveOriginals(refs: Set<String>): Map<String, List<String>> = withContext(io) {
        buildMap {
            for (ref in refs) {
                val lyrics = synchronized(lock) { memory[ref]?.lyrics } ?: cache.snapshot(ref) ?: pinned?.snapshot(ref) ?: continue
                val seen = HashSet<Pair<Long, String>>()
                put(ref, lyrics.lines.asSequence()
                    .filter { !it.isBackground && it.text.isNotBlank() }
                    .filter { !lyrics.synced || seen.add(kotlin.math.round(it.start * 1000).toLong() to it.text) }
                    .take(300).map { it.text.take(500) }.toList())
            }
        }
    }

    /** Текст для [trackRef]. */
    val state: StateFlow<LyricsState> = stateFlow.asStateFlow()

    val trackRef: StateFlow<String?> = trackRefFlow.asStateFlow()

    /** Сдвиги синхронизации по трекам, ref → мс. */
    val offsets: StateFlow<Map<String, Int>> get() = offsetStore.values

    /** Сбой одного поиска не должен отменять общий scope приложения: ошибку получает тот, кто ждёт `await`. */
    private val work = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    private class Slot(val lyrics: Lyrics?)

    private data class Refresh(
        val token: Int,
        val previous: Lyrics?,
        val downloaded: Lyrics?,
        val previousState: LyricsState,
        val running: Deferred<Lyrics?>?,
    )

    private val lock = Any()

    /** ref → текст (`null` внутри — «не найдено»), давно не нужные — в начале. */
    private val memory = object : LinkedHashMap<String, Slot>(MEMORY_MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Slot>): Boolean = size > MEMORY_MAX
    }
    private val inflight = mutableMapOf<String, Deferred<Lyrics?>>()

    /** ref → когда сверяли текст из кэша со своим текстом на сервере (раз в `LyricsServer.RECHECK_MS`). */
    private val ownChecked = mutableMapOf<String, Long>()

    /** Растёт при каждой смене трека — устаревшие ответы не применяются. */
    private var generation = 0
    private var refreshToken: Int? = null

    // MARK: текст

    /**
     * Текст трека: память → кэш → сеть. Повторный вызов для того же трека — без запроса. Вернулся, когда текст показан или
     * ясно, что его нет; смена трека посреди загрузки старый текст не показывает. После сетевого сбоя ([LyricsState.Failed])
     * повторный вызов пробует снова.
     */
    private val selection = MutableStateFlow<LyricEdition?>(null)
    val manual = selection.asStateFlow()
    private var loadedKey: String? = null
    internal fun editionKey(ref: String) = editions?.key(accountID(), ref)

    internal suspend fun versions(track: Track, key: String): List<LyricEdition> = withContext(io) {
        if (offline() || key != editionKey(track.ref) || trackRef.value != track.ref) return@withContext emptyList()
        val results = editions?.search(LyricsQuery.of(track)).orEmpty()
        if (offline() || key != editionKey(track.ref) || trackRef.value != track.ref) emptyList() else results
    }

    private val editionWrites = kotlinx.coroutines.sync.Mutex()
    internal suspend fun choose(track: Track, key: String, version: LyricEdition?): Boolean {
        val saved = withContext(io) {
            editionWrites.lock()
            try {
                if (trackRef.value != track.ref || key != editionKey(track.ref)) return@withContext false
                editions?.write(key, version) == true
            } finally { editionWrites.unlock() }
        }
        if (!saved) return false
        val token = synchronized(lock) {
            if (trackRef.value != track.ref || key != editionKey(track.ref) || loadedKey != key) return false
            generation += 1
            selection.value = version
            stateFlow.value = version?.let { display(track.ref, it.lyrics) } ?: LyricsState.Loading
            generation
        }
        if (version == null) show(track, token)
        return true
    }

    suspend fun load(track: Track) {
        val key = editionKey(track.ref)
        val token = synchronized(lock) {
            val current = state.value
            if (loadedKey == key && track.ref == trackRef.value && (refreshToken == generation ||
                    current is LyricsState.Found || current == LyricsState.Loading || current == LyricsState.NotFound)) return
            generation += 1
            loadedKey = key
            selection.value = null
            trackRefFlow.value = track.ref
            stateFlow.value = LyricsState.Loading
            generation
        }
        if (key != null) {
            val result = try {
                withContext(io) { editions?.read(key) }
            } catch (cancel: CancellationException) {
                synchronized(lock) { if (generation == token) stateFlow.value = LyricsState.Idle }
                throw cancel
            }
            synchronized(lock) {
                if (generation != token || key != editionKey(track.ref)) return
                if (result != null) {
                    selection.value = result
                    stateFlow.value = display(track.ref, result.lyrics)
                    return
                }
            }
        }
        show(track, token)
    }

    /** «Найти заново»: ищем мимо кэшей; старый текст остаётся, пока не найден подходящий новый. */
    suspend fun reload(track: Track, isCurrent: () -> Boolean = { true }) {
        withContext(io) {
            val ref = track.ref
            val account = accountID()
            val (token, previous, downloaded, previousState, running) = synchronized(lock) {
                if (selection.value != null || trackRef.value != ref || !isCurrent() || offline() || refreshToken == generation) return@withContext
                val previousState = state.value
                val downloaded = nonempty(pinned?.snapshot(ref))
                val previous = nonempty((previousState as? LyricsState.Found)?.original) ?: nonempty(memory[ref]?.lyrics)
                    ?: nonempty(cache.snapshot(ref)) ?: downloaded
                generation += 1
                refreshToken = generation
                stateFlow.value = if (previous != null) display(ref, previous) else LyricsState.Loading
                Refresh(generation, previous, downloaded, previousState, inflight.remove(ref))
            }
            running?.cancel()
            fun ownsScreen() = generation == token && trackRef.value == ref && isCurrent() && accountID() == account && !offline()
            try {
                provider.recheck(ref)
                if (!synchronized(lock) { ownsScreen() }) return@withContext
                val fresh = nonempty(provider.find(LyricsQuery.of(track)))
                currentCoroutineContext().ensureActive()
                synchronized(lock) {
                    if (!ownsScreen()) return@synchronized
                    if (fresh != null && canRefresh(previous, fresh) && canRefresh(downloaded, fresh)) {
                        cache.put(ref, fresh, clock())
                        if (pinned?.file(ref)?.exists() == true) pinned.put(ref, fresh, clock())
                        memory[ref] = Slot(fresh)
                        stateFlow.value = display(ref, fresh)
                    } else if (previous == null) {
                        stateFlow.value = LyricsState.NotFound
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                journal.note("тексты: повторный поиск не удался — ${error.javaClass.simpleName}")
                synchronized(lock) {
                    if (ownsScreen() && previous == null) stateFlow.value = LyricsState.Failed
                }
            } finally {
                synchronized(lock) {
                    if (refreshToken == token) refreshToken = null
                    if (generation == token && state.value == LyricsState.Loading) {
                        stateFlow.value = if (previousState == LyricsState.Loading) LyricsState.Idle else previousState
                    }
                }
            }
        }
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
        synchronized(lock) {
            generation += 1
            loadedKey = null
            selection.value = null
            trackRefFlow.value = null
            stateFlow.value = LyricsState.Idle
        }
    }

    /** Удалить из кэша старое (при старте приложения, на IO). В офлайне кэш не чистим: новый текст без сети не найти. */
    fun prune(): Int = if (offline()) 0 else cache.prune(clock(), isLiked)

    private suspend fun show(track: Track, token: Int) {
        val found = try {
            fetch(track)
        } catch (cancel: CancellationException) {
            // вызвавший ушёл, а поиск мы не доводили: не оставляем вечный «Loading» (если трек ещё наш)
            synchronized(lock) { if (token == generation) stateFlow.value = LyricsState.Idle }
            throw cancel
        } catch (error: Exception) {
            // сеть не ответила — тихо «Текст не найден» (не кэшируется, в следующий раз — снова в сеть)
            synchronized(lock) {
                if (token == generation) {
                    journal.note("тексты: поиск не удался — ${error.javaClass.simpleName}")
                    stateFlow.value = LyricsState.Failed
                }
            }
            return
        }
        synchronized(lock) {
            if (token == generation) {
                val latest = nonempty(memory[track.ref]?.lyrics ?: found)
                stateFlow.value = latest?.let { display(track.ref, it) } ?: LyricsState.NotFound
            }
        }
    }

    /** Память → кэш → сеть (одновременные запросы одного трека — один поиск). */
    private suspend fun fetch(track: Track): Lyrics? {
        val ref = track.ref
        val hit = withContext(io) {
            synchronized(lock) {
                if (trackRef.value == ref && refreshToken == generation) {
                    return@synchronized Slot((state.value as? LyricsState.Found)?.original)
                }
                memory[ref]?.let { return@synchronized it }
                val entry = cache.lookup(ref, clock())
                if (entry != null) {
                    return@synchronized Slot((entry as? LyricsCache.Cached.Text)?.lyrics).also { memory[ref] = it }
                }
                val offlineNow = offline()
                val downloaded = pinned?.get(ref, clock())
                if (downloaded != null && (downloaded.lyrics != null || offlineNow)) {
                    return@synchronized Slot(downloaded.lyrics).also { memory[ref] = it }
                }
                if (offlineNow) {
                    return@synchronized Slot(cache.snapshot(ref)).also { memory[ref] = it }
                }
                null
            }
        }
        if (hit != null) {
            hit.lyrics?.let { recheckOwn(track, it) }
            return hit.lyrics
        }
        return awaitSearch(track)
    }

    private suspend fun awaitSearch(track: Track): Lyrics? {
        val ref = track.ref
        val query = LyricsQuery.of(track)
        val job = synchronized(lock) {
            if (trackRef.value == ref && refreshToken == generation) return (state.value as? LyricsState.Found)?.original
            memory[ref]?.let { return it.lyrics }
            inflight[ref] ?: run {
                val account = accountID()
                lateinit var created: Deferred<Lyrics?>
                created = work.async(io, start = CoroutineStart.LAZY) {
                    val found = nonempty(provider.find(query))
                    currentCoroutineContext().ensureActive()
                    synchronized(lock) {
                        // Отменённая предзагрузка не пишет поверх более нового ручного поиска.
                        if (inflight[ref] !== created || account != accountID()) throw CancellationException("поиск устарел")
                        val saved = found ?: nonempty(cache.snapshot(ref)) ?: nonempty(pinned?.snapshot(ref))
                        cache.put(ref, saved, clock())
                        if (pinned?.file(ref)?.exists() == true) pinned.put(ref, saved, clock())
                        memory[ref] = Slot(saved)
                        saved
                    }
                }
                inflight[ref] = created
                created.invokeOnCompletion {
                    synchronized(lock) { if (inflight[ref] === created) inflight.remove(ref) }
                }
                created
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

    /** Для оценки в Хранилище, на IO. Сроки кэша не продлеваем, поиск не запускаем. */
    internal fun hasLocalText(ref: String): Boolean =
        nonempty(pinned?.snapshot(ref)) != null || nonempty(cache.snapshot(ref)) != null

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
        withContext(io) {
            synchronized(lock) {
                val ref = track.ref
                val candidate = nonempty(memory[ref]?.lyrics) ?: nonempty(found)
                val previous = nonempty(store.snapshot(ref))
                if (candidate != null && canRefresh(previous, candidate)) {
                    store.put(ref, candidate, clock())
                } else if (previous == null && candidate == null) {
                    store.put(ref, null, clock())
                }
            }
        }
    }

    /** Скачанный трек удалён. */
    fun unpin(ref: String) {
        synchronized(lock) { pinned?.remove(ref) }
    }

    /** Свой текст могли добавить, поменять или снять в админке (PACK_1 §5): кэш показываем сразу, сверяем фоном. */
    private fun recheckOwn(track: Track, cached: Lyrics) {
        val ref = track.ref
        val now = clock()
        if (offline()) return
        val account = accountID()
        val token = synchronized(lock) {
            if (refreshToken == generation || memory[ref]?.lyrics != cached || !LyricsServer.recheckDue(ownChecked[ref], now)) return
            ownChecked[ref] = now
            generation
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
            val saved = nonempty(fresh) ?: return@launch
            synchronized(lock) {
                if (generation != token || offline() || accountID() != account || memory[ref]?.lyrics != cached ||
                    !canRefresh(cached, saved)) return@synchronized
                cache.put(ref, saved, clock())
                memory[ref] = Slot(saved)
                if (trackRefFlow.value == ref && selection.value == null) stateFlow.value = display(ref, saved)
            }
        }
    }

    private fun nonempty(lyrics: Lyrics?): Lyrics? = lyrics?.takeIf { it.lines.any { line -> line.text.isNotBlank() } }

    private fun canRefresh(previous: Lyrics?, fresh: Lyrics): Boolean = when {
        previous == null -> true
        previous.synced && !fresh.synced -> false
        previous.wordSynced && !fresh.wordSynced -> false
        previous.source == LyricsServer.SOURCE -> fresh.source == LyricsServer.SOURCE
        else -> previous.source == Lyrics.LRCLIB || previous.source == Lyrics.GENIUS
    }

    // MARK: вокал для сведения (docs/BLEND.md, «После вокала»)

    private data class VocalMemo(
        val ref: String, val lyrics: Lyrics, val offset: Double, val durationMs: Double, val result: BlendVocalSnapshot?,
    )
    // Два дека обращаются по очереди. Обновление подсказки B не должно менять версию A.
    private val vocalMemos = LinkedHashMap<String, VocalMemo>(2, 0.75f, true)
    private var vocalRevision = 0

    /**
     * Где поют в треке [ref] — по уже загруженному синхронному тексту (сеть не трогает: нет текста — нет подсказки,
     * сведение работает по звуку). Тот же текст, сдвиг и длина — тот же снимок и та же версия.
     */
    fun blendVocals(ref: String, durationMs: Double): BlendVocalSnapshot? {
        val offset = offset(ref)
        return synchronized(lock) {
            val shown = (stateFlow.value as? LyricsState.Found)?.lyrics?.takeIf { trackRefFlow.value == ref }
            val loaded = shown ?: memory[ref]?.lyrics?.let { display(ref, it).lyrics }
            if (loaded == null || !loaded.synced) return@synchronized null
            val saved = vocalMemos[ref]
            if (saved != null && saved.ref == ref && saved.lyrics == loaded && saved.offset == offset &&
                saved.durationMs == durationMs
            ) return@synchronized saved.result
            val result = BlendVocalCues.timing(loaded, offset, durationMs)?.let { BlendVocalSnapshot(++vocalRevision, it) }
            vocalMemos[ref] = VocalMemo(ref, loaded, offset, durationMs, result)
            if (vocalMemos.size > 2) vocalMemos.remove(vocalMemos.keys.first())
            result
        }
    }

    // MARK: сдвиг синхронизации (LYRICS.md §5)

    /** Сдвиг текста трека, секунды (−15…+15). Прибавляется к позиции до поиска строки и слова. */
    private fun display(ref: String, original: Lyrics): LyricsState.Found {
        val correction = readDrift(LyricsDrift.key(accountID(), ref, original))
        return LyricsState.Found(correction?.applyTo(original) ?: original, original)
    }

    fun calibrate(ref: String, expected: Lyrics, drift: LyricsDrift?): Boolean = synchronized(lock) {
        val found = stateFlow.value as? LyricsState.Found ?: return false
        if (trackRefFlow.value != ref || found.original != expected) return false
        val adjusted = if (drift == null) expected else drift.applyTo(expected) ?: return false
        writeDrift(LyricsDrift.key(accountID(), ref, expected), drift)
        setOffset(0.0, ref)
        stateFlow.value = LyricsState.Found(adjusted, expected)
        true
    }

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
