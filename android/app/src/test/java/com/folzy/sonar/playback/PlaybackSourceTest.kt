package com.folzy.sonar.playback

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.Playable
import com.folzy.sonar.core.providers.YandexEditions
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Test

/** Откуда плеер берёт звук (`PlaybackSourcePlan`, `localFirst`) — порт правил `PlaybackEngine.source(for:)`. */
class PlaybackSourceTest {
    private val downloaded = LocalAudio(File("/data/Downloads/a.mp3"), "FLAC")
    private val cached = LocalAudio(File("/data/WaveCache/a.mp3"), "MP3 · офлайн")

    @Test
    fun preferredEditionBeatsTemporaryCacheButNotDownloadOrOffline() = runBlocking<Unit> {
        val explicit = Track("ym:1", "Song (Explicit)", "Artist", durationMs = 180000, explicit = true)
        val clean = explicit.copy(ref = "ym:2", title = "Song (Clean)", explicit = false)
        for ((track, setting) in listOf(explicit to true, clean to false)) {
            var offline = false
            var available = true
            var calls = 0
            val disk = object : LocalSources by FakeSources(cached = mapOf(track.ref to cached)) {
                override fun editionPreference(track: Track) = setting.takeIf { YandexEditions.needsAlternate(track, it) }
                override suspend fun preferredEdition(track: Track, censor: Boolean): Playable? {
                    calls++
                    assertEquals(setting, censor)
                    return if (available) Playable(StreamSource.File("https://synthetic.invalid/edition", "test"), null) else null
                }
            }
            val resolver = localFirst({ _,_,_,_ -> error("selected network is not needed") }, disk, { offline }, Dispatchers.Unconfined)
            assertEquals("https://synthetic.invalid/edition", resolver(track,false,false,false).url)
            available = false
            assertEquals(PlaybackSourcePlan.streamOf(cached), resolver(track,false,false,false))
            offline = true
            assertEquals(PlaybackSourcePlan.streamOf(cached), resolver(track,false,false,false))
            assertEquals(2,calls)
            val download = object : LocalSources by disk {
                override fun downloaded(ref: String) = this@PlaybackSourceTest.downloaded
            }
            offline = false
            val explicitResolver = localFirst({ _,_,_,_ -> error("download should win") }, download, { offline }, Dispatchers.Unconfined)
            assertEquals(PlaybackSourcePlan.streamOf(downloaded), explicitResolver(track,false,false,false))
            assertEquals(2,calls)
        }
    }

    @Test
    fun changingEditionPreferenceWhileCachedAlternateResolvesRejectsLateSource() = runBlocking<Unit> {
        val track = Track("ym:1", "Song (Explicit)", "Artist", durationMs = 180000, explicit = true)
        var setting = true
        val gate = CompletableDeferred<Unit>()
        val disk = object : LocalSources by FakeSources(cached = mapOf(track.ref to cached)) {
            override fun editionPreference(track: Track) = setting.takeIf { YandexEditions.needsAlternate(track, it) }
            override suspend fun preferredEdition(track: Track, censor: Boolean): Playable? {
                gate.await()
                return Playable(StreamSource.File("https://synthetic.invalid/stale", "test"), null)
            }
        }
        val resolver = localFirst({ _,_,_,_ -> error("unexpected network") },disk,{false},Dispatchers.Unconfined)
        val pending = async(start=CoroutineStart.UNDISPATCHED) { resolver(track,false,false,false) }
        setting = false
        gate.complete(Unit)
        assertFailsWith<CancellationException> { pending.await() }
        val shared = SharedAudio(track.ref,"one",StreamSource.File("https://synthetic.invalid/prepared","test"),null,true)
        assertTrue(shared.allowed(track.ref,"one",false,true))
        assertTrue(!shared.allowed(track.ref,"one",false,false))
        val original = shared.copy(editionCensor = false)
        assertTrue(original.allowed(track.ref,"one",false,false))
        assertTrue(!original.allowed(track.ref,"one",false,true))
        val offlineCopy = original.copy(source = StreamSource.File("file:/synthetic/local","test"))
        assertTrue(offlineCopy.allowed(track.ref,"one",true,true))
    }

    @Test
    fun downloadCompletedWhileEditionLookupPendingKeepsExactSelectedFile() = runBlocking<Unit> {
        val track = Track("ym:1", "Song (Explicit)", "Artist", durationMs = 180000, explicit = true)
        val gate = CompletableDeferred<Unit>()
        var newlyDownloaded: LocalAudio? = null
        val disk = object : LocalSources by FakeSources(cached = mapOf(track.ref to cached)) {
            override fun downloaded(ref: String) = newlyDownloaded
            override fun editionPreference(track: Track) = true
            override suspend fun preferredEdition(track: Track, censor: Boolean): Playable? {
                gate.await()
                return Playable(StreamSource.File("https://synthetic.invalid/edition","test"),null)
            }
        }
        val resolver = localFirst({ _,_,_,_ -> error("selected file is now downloaded") },disk,{false},Dispatchers.Unconfined)
        val pending = async(start=CoroutineStart.UNDISPATCHED) { resolver(track,false,false,false) }
        newlyDownloaded = downloaded
        gate.complete(Unit)
        assertEquals(PlaybackSourcePlan.streamOf(downloaded),pending.await())
    }

    @Test
    fun onlinePlainAttemptPlaysDownloadedFile() {
        val pick = PlaybackSourcePlan.pick(offline = false, fresh = false, safe = false, downloaded = downloaded, waveCached = cached)
        assertEquals(SourcePick.Local(downloaded), pick)
    }

    @Test
    fun downloadedBeatsWaveCache() {
        val pick = PlaybackSourcePlan.pick(offline = true, fresh = false, safe = false, downloaded = downloaded, waveCached = cached)
        assertEquals(SourcePick.Local(downloaded), pick)
    }

    @Test
    fun waveCacheIsUsedWhenNotDownloaded() {
        val pick = PlaybackSourcePlan.pick(offline = false, fresh = false, safe = false, downloaded = null, waveCached = cached)
        assertEquals(SourcePick.Local(cached), pick)
    }

    @Test
    fun onlineFreshOrSafeAttemptSkipsFileThatDidNotOpen() {
        assertEquals(SourcePick.Network, PlaybackSourcePlan.pick(false, fresh = true, safe = false, downloaded = downloaded, waveCached = cached))
        assertEquals(SourcePick.Network, PlaybackSourcePlan.pick(false, fresh = true, safe = true, downloaded = downloaded, waveCached = null))
    }

    @Test
    fun offlineAlwaysUsesFileEvenOnRetry() {
        val pick = PlaybackSourcePlan.pick(offline = true, fresh = true, safe = true, downloaded = null, waveCached = cached)
        assertEquals(SourcePick.Local(cached), pick)
    }

    @Test
    fun offlineWithoutFileIsUnavailableAndOnlineWithoutFileIsNetwork() {
        assertEquals(SourcePick.Unavailable, PlaybackSourcePlan.pick(true, fresh = false, safe = false, downloaded = null, waveCached = null))
        assertEquals(SourcePick.Network, PlaybackSourcePlan.pick(false, fresh = false, safe = false, downloaded = null, waveCached = null))
    }

    @Test
    fun streamIsFileUriWithQuality() {
        val stream = PlaybackSourcePlan.streamOf(LocalAudio(File("/data/dir with space/a#1.mp3"), "FLAC"))
        assertIs<StreamSource.File>(stream)
        assertTrue(stream.url.startsWith("file:/"), stream.url)
        assertTrue(stream.url.contains("dir%20with%20space"), stream.url)
        assertTrue(stream.url.contains("a%231.mp3"), stream.url)
        assertEquals("FLAC", stream.quality)
    }

    @Test fun preparedSharedSourceCannotCrossAccountsTracksOrOfflineBoundary() {
        val online = SharedAudio("sc:123", "one", StreamSource.File("https://media.example.test/test", "test"), null)
        assertTrue(online.allowed("sc:123", "one", false, false))
        assertTrue(!online.allowed("sc:124", "one", false, false))
        assertTrue(!online.allowed("sc:123", "two", false, false))
        assertTrue(!online.allowed("sc:123", "one", true, false))
        assertTrue(online.copy(source = StreamSource.File("file:/synthetic/demo", "test")).allowed("sc:123", "one", true, false))
    }

    @Test fun provisionalDecoderNeverRetriesOrSkipsAndOnlyItsOwnTagCanFinish() {
        val first = SharedDecoderGate()
        val second = SharedDecoderGate() // same media ID, fresh attempt
        val outcomes = mutableListOf<Boolean>()
        var ordinaryRetries = 0
        fun event(tag: Any?, ready: Boolean) {
            if (!second.consume(tag, ready) { outcomes += it }) ordinaryRetries++
        }
        event(first.tag, true); event(first.tag, false); event(null, true)
        assertTrue(outcomes.isEmpty())
        event(second.tag, false)
        assertEquals(listOf(false), outcomes)
        assertEquals(0, ordinaryRetries)
    }

    private class FakeSources(val downloaded: Map<String, LocalAudio> = emptyMap(), val cached: Map<String, LocalAudio> = emptyMap()) : LocalSources {
        override fun downloaded(ref: String) = downloaded[ref]

        override fun waveCached(ref: String) = cached[ref]
    }

    @Test
    fun slowExpiredUrlLosesToNewOfflineCopyEvenOnLastRetry() = runBlocking<Unit> {
        val track = Track("sc:1", "Test", "Studio")
        for (lateFailure in listOf(false, true)) {
            var offline = false
            var calls = 0
            val gate = CompletableDeferred<Unit>()
            val local = mutableMapOf<String, LocalAudio>()
            val resolver = localFirst({ _, fresh, _, _ ->
                calls++
                assertTrue(fresh)
                gate.await()
                if (lateFailure) throw ServiceError("expired")
                StreamSource.File("https://stale.invalid/old", "old")
            }, FakeSources(local, mapOf(track.ref to cached)), { offline }, Dispatchers.Unconfined)
            val pending = async(start = CoroutineStart.UNDISPATCHED) { resolver(track, true, false, true) }
            assertEquals(1, calls)
            local[track.ref] = downloaded
            offline = true
            gate.complete(Unit)
            assertEquals(PlaybackSourcePlan.streamOf(downloaded), pending.await())
            assertEquals(1, calls)
        }
    }

    @Test
    fun decisionsMatchLatestIntentAndGiveOfflineCopyOneChance() {
        fun decision(active: Boolean = true, changed: Boolean = false, started: Boolean = false,
                     offline: Boolean = false, fromDisk: Boolean = false, available: Boolean = false) =
            PlaybackSourcePlan.afterWait(active, changed, started, offline, fromDisk, available)
        assertEquals(ResolvedAction.Ignore, decision(active = false, changed = true))
        assertEquals(ResolvedAction.Ignore, decision(active = false, offline = true, available = true))
        assertEquals(ResolvedAction.Reload, decision(changed = true))
        assertEquals(ResolvedAction.Pause, decision(offline = true))
        assertEquals(ResolvedAction.Reload, decision(offline = true, available = true))
        assertEquals(ResolvedAction.Apply, decision(offline = true, available = true, fromDisk = true))
        assertEquals(ResolvedAction.Apply, decision(offline = true, available = true, started = true))
        assertEquals(ResolvedAction.Apply, decision())
    }

    @Test
    fun foreignCancellationReloadsOnceInsteadOfLoadingForever() {
        assertEquals(ResolvedAction.Ignore, PlaybackSourcePlan.afterCancel(active = false, repeated = false))
        assertEquals(ResolvedAction.Reload, PlaybackSourcePlan.afterCancel(active = true, repeated = false))
        assertEquals(ResolvedAction.Pause, PlaybackSourcePlan.afterCancel(active = true, repeated = true))
    }

    @Test
    fun lateNetworkErrorAfterSwitchIsCancellationNotMissingTrack() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        var published = false
        val resolver = localFirst({ _, _, _, _ ->
            withContext(NonCancellable) { gate.await() }
            throw ServiceError("404")
        }, FakeSources(), { false }, Dispatchers.Unconfined)
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                resolver(Track("sc:1", "Studio", "Demo"), true, false, false)
            } catch (_: ServiceError) {
                published = true
            }
        }
        pending.cancel()
        gate.complete(Unit)
        pending.join()
        assertTrue(!published)
    }

    @Test
    fun cancelledResolverCannotPublishLateErrorOrReady() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val seen = mutableListOf<String>()
        val resolver = localFirst({ _, _, _, _ ->
            withContext(NonCancellable) { gate.await() }
            StreamSource.File("https://stale.invalid/old", "old")
        }, FakeSources(), { false }, Dispatchers.Unconfined)
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            seen += resolver(Track("sc:1", "Studio", "Demo"), true, false, false).url
        }
        pending.cancel()
        gate.complete(Unit)
        pending.join()
        assertTrue(seen.isEmpty())
    }

    private class CountingNetwork {
        var calls = 0
        val resolver: Resolver = { _, _, _, _ ->
            calls += 1
            StreamSource.File("https://example.com/s.mp3", "MP3 320")
        }
    }

    private val track = Track(ref = "sc:1", title = "t", artist = "a", durationMs = 1000)

    @Test
    fun explicitOtherProviderBeatsOriginalDownloadOnlyWhenOnline() = runBlocking<Unit> {
        val disk = object : LocalSources by FakeSources(mapOf(track.ref to downloaded)) {
            override fun preferNetwork(ref: String) = ref == track.ref
        }
        var offline = false
        val provider = CountingNetwork()
        val resolver = localFirst(provider.resolver, disk, isOffline = { offline })
        assertTrue(resolver(track, false, false, false).url.startsWith("https:"))
        offline = true
        assertTrue(resolver(track, false, false, false).url.startsWith("file:"))
        assertEquals(1, provider.calls)
        offline = false
        assertTrue(resolver(track, false, false, false).url.startsWith("https:"))
        assertEquals(2, provider.calls)
    }

    @Test
    fun networkDropsBeforeOfflineFlagAndSelectedProviderDoesNotAnswer() = runBlocking<Unit> {
        val disk = object : LocalSources by FakeSources(mapOf(track.ref to downloaded)) {
            override fun preferNetwork(ref: String) = true
        }
        var calls = 0
        val resolver = localFirst({ _, _, _, _ ->
            calls++
            throw ServiceError("offline")
        }, disk, isOffline = { false })
        assertEquals(PlaybackSourcePlan.streamOf(downloaded), resolver(track, false, false, false))
        assertEquals(1, calls)
        // Вторая попытка после ошибки чтения не должна снова открыть тот же файл.
        assertFailsWith<ServiceError> { resolver(track, true, false, false) }
        assertEquals(2, calls)
    }

    @Test
    fun resolverPlaysLocalFileWithoutTouchingNetworkOffline() = runBlocking {
        val network = CountingNetwork()
        val resolver = localFirst(network.resolver, FakeSources(downloaded = mapOf("sc:1" to downloaded)), isOffline = { true })

        val source = resolver(track, false, false, false)

        assertIs<StreamSource.File>(source)
        assertTrue(source.url.startsWith("file:/"))
        assertEquals("FLAC", source.quality)
        assertEquals(0, network.calls)
    }

    @Test
    fun resolverFallsToNetworkOnlineWithoutFile() = runBlocking {
        val network = CountingNetwork()
        val resolver = localFirst(network.resolver, FakeSources(), isOffline = { false })

        val source = resolver(track, false, false, false)

        assertEquals("https://example.com/s.mp3", source.url)
        assertEquals(1, network.calls)
    }

    @Test
    fun resolverUsesNetworkOnFreshRetryOnline() = runBlocking {
        val network = CountingNetwork()
        val resolver = localFirst(network.resolver, FakeSources(downloaded = mapOf("sc:1" to downloaded)), isOffline = { false })

        resolver(track, true, false, false)

        assertEquals(1, network.calls)
    }

    @Test
    fun resolverFailsOfflineWithoutFile() {
        val network = CountingNetwork()
        val resolver = localFirst(network.resolver, FakeSources(), isOffline = { true })

        val error = assertFailsWith<ServiceError> { runBlocking { resolver(track, false, false, false) } }

        assertEquals("Нет в офлайне — скачай трек, пока есть сеть", error.message)
        assertEquals(0, network.calls)
    }

    @Test
    fun resolverLooksUpFilesOffTheCallingThread() {
        val callerThread = Thread.currentThread()
        val seen = mutableListOf<Thread>()
        val sources = object : LocalSources {
            override fun downloaded(ref: String): LocalAudio? {
                seen += Thread.currentThread()
                return null
            }

            override fun waveCached(ref: String): LocalAudio? {
                seen += Thread.currentThread()
                return null
            }
        }
        val resolver = localFirst(CountingNetwork().resolver, sources, isOffline = { false })

        runBlocking { resolver(track, false, false, false) }

        assertEquals(2, seen.size)
        assertTrue(seen.none { it === callerThread }, "File.exists не на потоке вызывающего (главном)")
    }
}
