package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.model.Track
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test

/** `LyricsStore`: память → кэш → поиск, смена трека посреди загрузки, «не найдено», сбой, сдвиги. */
class LyricsStoreTest {
    private lateinit var dir: File
    private lateinit var cache: LyricsCache
    private lateinit var job: Job
    private var now = 1_700_000_000_000L
    private val saved = mutableListOf<Map<String, Int>>()

    private val a = Track(ref = "sc:1", title = "A", artist = "X", durationMs = 100_000)
    private val b = Track(ref = "sc:2", title = "B", artist = "X", durationMs = 100_000)

    @Before
    fun setUp() {
        dir = File.createTempFile("lyrics-store", "").also { it.delete(); it.mkdirs() }
        cache = LyricsCache(dir)
        job = Job()
    }

    @After
    fun tearDown() {
        job.cancel()
        dir.deleteRecursively()
    }

    private fun lyrics(text: String) =
        Lyrics.build(listOf(LyricLine(0, 1.0, 2.0, text, emptyList())), synced = true, source = "lrclib")

    /** Поставщик: ответ по ref через [answer], всё записывается. */
    private class Provider(var answer: suspend (LyricsQuery) -> Lyrics?) : LyricsProviding {
        val finds = java.util.concurrent.CopyOnWriteArrayList<String>()
        val rechecked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val own = java.util.concurrent.CopyOnWriteArrayList<String>()
        var ownResult: Lyrics? = null

        override suspend fun find(query: LyricsQuery): Lyrics? {
            finds += query.key
            return answer(query)
        }

        override suspend fun recheck(key: String) {
            rechecked += key
        }

        override suspend fun recheckOwn(query: LyricsQuery, cached: Lyrics): Lyrics? {
            own += query.key
            return ownResult
        }
    }

    private fun store(
        provider: LyricsProviding,
        offline: Boolean = false,
        isLiked: (String) -> Boolean = { false },
        initial: Map<String, Int> = emptyMap(),
        pinned: LyricsCache? = null,
        accountID: () -> String? = { null },
        editions: LyricEditions? = null,
        drift: MutableMap<String, LyricsDrift> = mutableMapOf(),
    ) = LyricsStore(
        provider = provider,
        cache = cache,
        offsetStore = LyricsOffsets(initial) { saved += it },
        scope = CoroutineScope(job + Dispatchers.Default),
        isLiked = isLiked,
        offline = { offline },
        clock = { now },
        io = Dispatchers.Default,
        pinned = pinned,
        accountID = accountID,
        editions = editions,
        readDrift = drift::get,
        writeDrift = { key, pair -> if (pair == null) drift.remove(key) else drift[key] = pair },
    )

    private fun LyricsStore.foundText(): String? = (state.value as? LyricsState.Found)?.lyrics?.lines?.first()?.text

    @Test
    fun manualChoiceIsLocalToOwnerAndOccurrenceAndWorksOffline() = runBlocking {
        var owner = "one"
        val provider = Provider { lyrics("automatic") }
        val versions = LyricEditions(File(dir, "versions"), { "test" }, Lrclib(object : LyricsTransport {
            override suspend fun send(request: okhttp3.Request, timeoutMs: Long): LyricsResponse = error("offline")
        }))
        fun open() = store(provider, offline = true, editions = versions, accountID = { owner })
        val s = open()
        val row = LyricEdition("X", "A", 100.0, lyrics("picked"))
        s.load(a)
        val id = s.editionKey(a.ref)!!
        assertTrue(s.choose(a, id, row))
        assertEquals("picked", s.foundText())
        assertTrue(s.versions(a, id).isEmpty())
        val next = open()
        next.load(a)
        assertEquals("picked", next.foundText())
        owner = "two"
        next.load(a)
        assertNull(next.manual.value)
        assertNull(next.foundText())
        assertTrue(!next.choose(a, id, row))
        owner = "one"
        next.load(b)
        assertTrue(!next.choose(a, id, null))
        next.load(a)
        assertTrue(next.choose(a, id, null))
        assertNull(next.manual.value)
        assertNull(versions.read(id))
    }

    @Test
    fun alignTwoMarksRestoreAndResetWithoutChangingCache() = runBlocking {
        val rows = listOf(0.0, 10.0, 60.0, 110.0, 160.0).mapIndexed { i, t ->
            LyricLine(i, t, t + 4, "Row $i", listOf(LyricWord(t + 1, t + 3, "A")))
        }
        val original = Lyrics.build(rows, true, "test")
        val edits = mutableMapOf<String, LyricsDrift>()
        val provider = Provider { original }
        val first = store(provider, drift = edits)
        first.load(a)
        first.setOffset(0.5, a.ref)
        val marks = LyricsDrift(LyricMark(1, 12.0), LyricMark(3, 114.0))
        check(!first.calibrate(a.ref, original, marks.copy(last = LyricMark(3, 5.0))))
        check(first.calibrate(a.ref, original, marks))
        assertEquals(0.0, first.offset(a.ref))
        val second = store(provider, drift = edits)
        second.load(a)
        val result = (second.state.value as LyricsState.Found).lyrics
        listOf(1.8, 12.0, 63.0, 114.0, 165.0).forEachIndexed { i, t ->
            check(kotlin.math.abs(t - result.lines[i].start) < 0.00001)
        }
        check(kotlin.math.abs(result.lines[2].words.first().end - 66.06) < 0.00001)
        val other = store(provider, accountID = { "other" }, drift = edits)
        other.load(a)
        assertEquals(original, (other.state.value as LyricsState.Found).lyrics)
        check(second.calibrate(a.ref, original, null))
        assertEquals(original, (second.state.value as LyricsState.Found).lyrics)
        check(edits.isEmpty())
    }

    @Test
    fun blendKeepsBothVocalRevisionsWhenPlanningAThenBRepeatedly() = runBlocking {
        val lines = List(10) { i -> LyricLine(i, 4.0 + i * 10, 6.0 + i * 10, "Одна строка $i", emptyList()) }
        val provider = Provider { Lyrics.build(lines, synced = true, source = "test") }
        val store = store(provider)
        store.load(a)
        store.load(b)
        val first = checkNotNull(store.blendVocals(a.ref, 100_000.0))
        val second = checkNotNull(store.blendVocals(b.ref, 100_000.0))
        repeat(10) {
            assertEquals(first.revision, store.blendVocals(a.ref, 100_000.0)?.revision)
            assertEquals(second.revision, store.blendVocals(b.ref, 100_000.0)?.revision)
        }
        store.setOffset(0.25, b.ref)
        assertTrue(second.revision != store.blendVocals(b.ref, 100_000.0)?.revision)
        assertEquals(first.revision, store.blendVocals(a.ref, 100_000.0)?.revision)
        assertEquals(2, provider.finds.size)
    }

    @Test
    fun `pinned text of a downloaded track outlives the cache and plays offline`() = runBlocking {
        val pinnedDir = File(dir, "pinned")
        val pinned = LyricsCache(pinnedDir)
        val online = store(Provider { lyrics("из сети") }, pinned = pinned)
        online.pin(a)
        assertIs<LyricsCache.Cached.Text>(pinned.lookup("sc:1", now))

        // чистка кэша текстов пакет не трогает; без сети и без кэша текст берётся из пакета
        cache.remove("sc:1")
        val provider = Provider { throw IOException("нет сети") }
        val offline = store(provider, offline = true, pinned = pinned)
        offline.load(a)
        assertEquals("из сети", offline.foundText())
        assertTrue(provider.finds.isEmpty())
    }

    @Test
    fun `unpin removes the pinned text`() = runBlocking {
        val pinned = LyricsCache(File(dir, "pinned"))
        val store = store(Provider { lyrics("x") }, pinned = pinned)
        store.pin(a)
        assertTrue(pinned.file("sc:1").exists())
        store.unpin("sc:1")
        assertTrue(!pinned.file("sc:1").exists())
    }

    @Test
    fun `search result is shown and cached`() = runBlocking {
        val provider = Provider { lyrics("текст ${it.key}") }
        val store = store(provider)
        assertEquals(LyricsState.Idle, store.state.value)
        store.load(a)
        assertEquals("текст sc:1", store.foundText())
        assertEquals("sc:1", store.trackRef.value)
        assertIs<LyricsCache.Cached.Text>(cache.lookup("sc:1", now))
        Unit
    }

    @Test
    fun `second load of the same track does not search again`() = runBlocking {
        val provider = Provider { lyrics("x") }
        val store = store(provider)
        store.load(a)
        store.load(a)
        assertEquals(listOf("sc:1"), provider.finds.toList())
    }

    @Test
    fun `memory then cache then search`() = runBlocking {
        val provider = Provider { lyrics("из сети") }
        cache.put("sc:2", lyrics("из кэша"), now)
        val store = store(provider)
        store.load(b)
        assertEquals("из кэша", store.foundText())
        assertTrue(provider.finds.isEmpty())

        store.load(a)
        store.load(b) // теперь из памяти, даже если файл пропал
        cache.remove("sc:2")
        store.load(a)
        store.load(b)
        assertEquals("из кэша", store.foundText())
        assertEquals(listOf("sc:1"), provider.finds.toList())
    }

    @Test
    fun `track change mid load never shows the old text`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val provider = Provider { query ->
            if (query.key == "sc:1") gate.await()
            lyrics("текст ${query.key}")
        }
        val store = store(provider)
        val first = async(Dispatchers.Default) { store.load(a) }
        while (provider.finds.isEmpty()) delay(5)
        store.load(b)
        assertEquals("текст sc:2", store.foundText())
        gate.complete(Unit)
        first.await()
        assertEquals("sc:2", store.trackRef.value)
        assertEquals("текст sc:2", store.foundText())
        // старый текст всё равно лёг в кэш — пригодится, когда трек вернётся
        assertIs<LyricsCache.Cached.Text>(cache.lookup("sc:1", now))
        Unit
    }

    @Test
    fun `not found is cached for 30 minutes`() = runBlocking {
        val provider = Provider { null }
        val store = store(provider)
        store.load(a)
        assertEquals(LyricsState.NotFound, store.state.value)

        val again = store(provider) // новый запуск — память пуста, «не найдено» в кэше
        again.load(a)
        assertEquals(LyricsState.NotFound, again.state.value)
        assertEquals(1, provider.finds.size)

        now += LyricsCache.RECHECK_MS
        val later = store(provider)
        later.load(a)
        assertEquals(2, provider.finds.size)
    }

    @Test
    fun `empty lines count as not found`() = runBlocking {
        val store = store(Provider { Lyrics(emptyList(), synced = false, source = "x") })
        store.load(a)
        assertEquals(LyricsState.NotFound, store.state.value)
    }

    @Test
    fun `network failure is Failed and not cached and next load retries`() = runBlocking {
        var broken = true
        val provider = Provider { if (broken) throw IOException("нет сети") else lyrics("ок") }
        val store = store(provider)
        store.load(a)
        assertEquals(LyricsState.Failed, store.state.value)
        assertNull(cache.lookup("sc:1", now))
        broken = false
        store.load(a)
        assertEquals("ок", store.foundText())
        assertEquals(2, provider.finds.size)
    }

    @Test
    fun `preload fills memory without touching the screen`() = runBlocking {
        val provider = Provider { lyrics("предзагрузка") }
        val store = store(provider)
        store.preload(b)
        assertEquals(LyricsState.Idle, store.state.value)
        assertNull(store.trackRef.value)
        store.load(b)
        assertEquals("предзагрузка", store.foundText())
        assertEquals(1, provider.finds.size)
    }

    @Test
    fun `preload swallows failures`() = runBlocking {
        val store = store(Provider { throw IOException("нет сети") })
        store.preload(b)
        assertEquals(LyricsState.Idle, store.state.value)
    }

    @Test
    fun `reload goes past memory and cache and resets misses`() = runBlocking {
        var text = "старый"
        val provider = Provider { lyrics(text) }
        val store = store(provider)
        store.load(a)
        text = "новый"
        store.reload(a)
        assertEquals("новый", store.foundText())
        assertEquals(listOf("sc:1"), provider.rechecked.toList())
        assertEquals(2, provider.finds.size)
    }

    @Test
    fun `repeat search keeps visible and disk text on miss or network error`() = runBlocking {
        val old = lyrics("старая тестовая строка")
        val provider = Provider { old }
        val store = store(provider)
        store.load(a)
        store.setOffset(1.5, a.ref)
        val cached = cache.file(a.ref).readBytes().toList()
        provider.answer = { null }
        store.reload(a)
        assertEquals(LyricsState.Found(old), store.state.value)
        assertEquals(cached, cache.file(a.ref).readBytes().toList())

        provider.answer = { throw IOException("synthetic transport error") }
        store.reload(a)
        assertEquals(LyricsState.Found(old), store.state.value)
        assertEquals(1.5, store.offset(a.ref))
        assertEquals(cached, cache.file(a.ref).readBytes().toList())

        val offline = store(provider, offline = true)
        offline.load(a)
        offline.reload(a)
        assertEquals(LyricsState.Found(old), offline.state.value)
        assertEquals(listOf(a.ref, a.ref, a.ref), provider.finds.toList())
    }

    @Test
    fun `repeat search skips downloaded cache for fresh synced result with no downgrade`() = runBlocking {
        val pinned = LyricsCache(File(dir, "pinned"))
        val plain = lyrics("строка без времени").copy(source = Lyrics.GENIUS, synced = false)
        val synced = lyrics("строка со временем")
        val provider = Provider { plain }
        val store = store(provider, pinned = pinned)
        store.pin(a)
        cache.remove(a.ref)
        store.load(a)
        provider.answer = { synced }
        store.reload(a)
        assertEquals(LyricsState.Found(synced), store.state.value)
        assertEquals(synced, pinned.snapshot(a.ref))
        provider.answer = { plain }
        store.reload(a)
        assertEquals(LyricsState.Found(synced), store.state.value)
        assertEquals(synced, pinned.snapshot(a.ref))
    }

    @Test
    fun `repeat search retains word timing in display and positive cache`() = runBlocking {
        val line = LyricLine(0, 1.0, 2.0, "Тестовая строка", emptyList())
        val words = listOf(
            LyricWord(1.0, 1.5, "Тестовая"),
            LyricWord(1.5, 2.0, "строка", spaceAfter = false),
        )
        val timed = Lyrics.build(listOf(line.copy(words = words)), synced = true, source = LyricsServer.SOURCE)
        val lineOnly = Lyrics.build(listOf(line), synced = true, source = LyricsServer.SOURCE)
        assertTrue(timed.wordSynced)
        assertTrue(!lineOnly.wordSynced)

        val provider = Provider { timed }
        val store = store(provider)
        store.load(a)
        provider.answer = { lineOnly }
        store.reload(a)

        assertEquals(listOf(a.ref, a.ref), provider.finds.toList())
        assertEquals(LyricsState.Found(timed), store.state.value)
        assertEquals(timed, cache.snapshot(a.ref))
    }

    @Test
    fun `repeat search protects curated and unknown sources from external text`() = runBlocking {
        for (source in listOf(LyricsServer.SOURCE, "fixture-import")) {
            cache.remove(a.ref)
            val curated = lyrics("своя тестовая строка").copy(source = source)
            val provider = Provider { curated }
            val store = store(provider)
            store.load(a)
            provider.answer = { lyrics("другая строка") }
            store.reload(a)
            assertEquals(LyricsState.Found(curated), store.state.value)
            assertEquals(curated, cache.snapshot(a.ref))
            provider.answer = { curated.copy(synced = false) }
            store.reload(a)
            assertEquals(LyricsState.Found(curated), store.state.value)
        }
    }

    @Test
    fun `late refresh cannot commit after changing track or account`() = runBlocking {
        for (switchTrack in listOf(true, false)) {
            val account = java.util.concurrent.atomic.AtomicReference("fixture-a")
            val old = lyrics("старая строка")
            val next = lyrics("строка другого трека")
            val provider = Provider { old }
            val store = store(provider, accountID = { account.get() })
            store.load(a)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            provider.answer = { query ->
                if (query.key == b.ref) next else {
                    entered.complete(Unit)
                    release.await()
                    lyrics("поздняя строка")
                }
            }
            val search = async { store.reload(a) }
            withTimeout(2_000) { entered.await() }
            assertEquals(LyricsState.Found(old), store.state.value)
            if (switchTrack) store.load(b) else account.set("fixture-b")
            release.complete(Unit)
            search.await()
            assertEquals(LyricsState.Found(if (switchTrack) next else old), store.state.value)
            assertEquals(old, cache.snapshot(a.ref))
        }
    }

    @Test
    fun `background miss does not erase cached own text`() = runBlocking {
        val own = lyrics("своя строка").copy(source = LyricsServer.SOURCE)
        cache.put(a.ref, own, now)
        val queried = CompletableDeferred<Unit>()
        val provider = object : LyricsProviding {
            override suspend fun find(query: LyricsQuery): Lyrics? = null
            override suspend fun recheckOwn(query: LyricsQuery, cached: Lyrics): Lyrics {
                queried.complete(Unit)
                return Lyrics(emptyList(), synced = false, source = "")
            }
        }
        val store = store(provider)
        store.load(a)
        withTimeout(2_000) { queried.await() }
        delay(25)
        assertEquals(LyricsState.Found(own), store.state.value)
        assertEquals(own, cache.snapshot(a.ref))
    }

    @Test
    fun `reset forgets the current track`() = runBlocking {
        val store = store(Provider { lyrics("x") })
        store.load(a)
        store.reset()
        assertEquals(LyricsState.Idle, store.state.value)
        assertNull(store.trackRef.value)
    }

    @Test
    fun `cancelled load does not leave Loading behind`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val provider = Provider { gate.await(); lyrics("x") }
        val store = store(provider)
        val loading = async(Dispatchers.Default) { store.load(a) }
        while (provider.finds.isEmpty()) delay(5)
        assertEquals(LyricsState.Loading, store.state.value)
        loading.cancelAndJoin()
        assertEquals(LyricsState.Idle, store.state.value)
        gate.complete(Unit)
        Unit
    }

    @Test
    fun `offline uses any cached entry even stale not found`() = runBlocking {
        cache.put("sc:1", null, now - 10 * LyricsCache.RECHECK_MS)
        val provider = Provider { lyrics("из сети") }
        val store = store(provider, offline = true)
        store.load(a)
        assertEquals(LyricsState.NotFound, store.state.value)
        assertTrue(provider.finds.isEmpty())
    }

    @Test
    fun `cached text is rechecked against own text once in six hours`() = runBlocking {
        val provider = Provider { lyrics("сеть") }
        val own = lyrics("свой").copy(source = LyricsServer.SOURCE)
        provider.ownResult = own
        cache.put("sc:1", lyrics("старый"), now)
        val store = store(provider)
        store.load(a)
        withTimeoutPoll { store.foundText() == "свой" }
        assertEquals("свой", store.foundText())
        assertEquals(own, (cache.lookup("sc:1", now) as LyricsCache.Cached.Text).lyrics)

        store.reset()
        store.load(a)
        delay(50)
        assertEquals(1, provider.own.size) // ещё не пора
    }

    private suspend fun withTimeoutPoll(condition: () -> Boolean) {
        repeat(200) {
            if (condition()) return
            delay(10)
        }
    }

    @Test
    fun `prune is skipped offline and honours liked tracks`() {
        val day = 86_400_000L
        cache.put("sc:old", lyrics("x"), now - 10 * day)
        cache.put("sc:liked", lyrics("y"), now - 10 * day)
        assertEquals(0, store(Provider { null }, offline = true).prune())
        assertEquals(1, store(Provider { null }, isLiked = { it == "sc:liked" }).prune())
    }

    @Test
    fun `offsets persist and clamp`() {
        val store = store(Provider { null }, initial = mapOf("sc:1" to 250))
        assertEquals(0.25, store.offset("sc:1"), 1e-9)
        assertEquals(0.0, store.offset("sc:2"), 1e-9)
        store.setOffset(1.5, "sc:2")
        assertEquals(1.5, store.offset("sc:2"), 1e-9)
        assertEquals(mapOf("sc:1" to 250, "sc:2" to 1500), saved.last())
        store.setOffset(99.0, "sc:2")
        assertEquals(15.0, store.offset("sc:2"), 1e-9)
        store.setOffset(0.0, "sc:2")
        assertEquals(mapOf("sc:1" to 250), saved.last())
        assertEquals(mapOf("sc:1" to 250), store.offsets.value)
    }

    @Test
    fun `offsets json round trip tolerates garbage`() {
        val map = mapOf("sc:1" to -250, "ym:5" to 100)
        assertEquals(map, LyricsOffsets.load(LyricsOffsets.save(map)))
        assertEquals(emptyMap(), LyricsOffsets.load("мусор"))
        assertEquals(emptyMap(), LyricsOffsets.load(null))
    }

    @Test
    fun `memory is bounded`() = runBlocking {
        val provider = Provider { lyrics("x") }
        val store = store(provider)
        repeat(LyricsStore.MEMORY_MAX + 5) { store.preload(Track(ref = "sc:m$it", title = "t", artist = "a")) }
        cache.prune(now + 100 * 86_400_000L) { false } // файлов нет — память единственный источник
        store.preload(Track(ref = "sc:m${LyricsStore.MEMORY_MAX + 4}", title = "t", artist = "a"))
        assertEquals(LyricsStore.MEMORY_MAX + 5, provider.finds.size) // последний в памяти — нового поиска нет
        store.preload(Track(ref = "sc:m0", title = "t", artist = "a"))
        assertEquals(LyricsStore.MEMORY_MAX + 6, provider.finds.size) // первый вытеснен и кэш пуст — снова ищем
    }
}
