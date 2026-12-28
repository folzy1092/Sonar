package com.folzy.sonar.core.importer

import android.app.Activity
import android.app.Instrumentation
import com.folzy.sonar.core.sync.checkPairedSync
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarActivity
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.downloads.DownloadFetcher
import com.folzy.sonar.core.downloads.DownloadStore
import com.folzy.sonar.core.history.PlayLog
import com.folzy.sonar.core.history.PlaySpan
import com.folzy.sonar.features.settings.AccountSyncRows
import com.folzy.sonar.core.sync.SyncStatus
import com.folzy.sonar.core.sync.SyncEngine
import com.folzy.sonar.features.settings.AudioStorageRows
import com.folzy.sonar.playback.blend.AudioStorage
import com.folzy.sonar.playback.blend.BlendAnalysisFiles
import com.folzy.sonar.playback.blend.StitchReaders
import com.folzy.sonar.core.lyrics.LyricLine
import com.folzy.sonar.core.lyrics.Lyrics
import com.folzy.sonar.core.lyrics.LyricsCache
import com.folzy.sonar.core.lyrics.LyricsOffsets
import com.folzy.sonar.core.lyrics.LyricsProviding
import com.folzy.sonar.core.lyrics.LyricsQuery
import com.folzy.sonar.core.lyrics.LyricsState
import com.folzy.sonar.core.lyrics.LyricsStore
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.PlaylistContents
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.features.library.ImportScreen
import com.folzy.sonar.features.library.ImportSession
import com.folzy.sonar.features.library.ImportUndoDialog
import com.folzy.sonar.features.player.LyricsMenuSheet
import com.folzy.sonar.features.settings.PlaylistPack
import com.folzy.sonar.features.stats.ListeningCalendar
import com.folzy.sonar.ui.theme.LibraryDensity
import com.folzy.sonar.ui.theme.LibraryDensitySetting
import com.folzy.sonar.ui.theme.LocalLibraryDensity
import com.folzy.sonar.ui.theme.SonarTheme
import com.folzy.sonar.ui.theme.TypeGrid
import com.folzy.sonar.ui.theme.TypeGridShelf
import com.folzy.sonar.ui.theme.TypeGridSetting
import com.folzy.sonar.ui.theme.LocalTypeGrid
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.features.home.MosaicCard
import com.folzy.sonar.features.player.PlayerTitleBlock
import com.folzy.sonar.features.settings.ToggleRow
import com.folzy.sonar.ui.theme.Theme
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Два отдельных запуска instrumentation. Для write дождаться CHECKPOINT и прервать процесс, затем resume.
 * В режиме preview выбрать повторы, сохранить и подтвердить отмену после изменения второй песни.
 * Использует только тестовую папку, собственный PlaylistStore и синтетический каталог. */
class ImportRecoveryCheck : Instrumentation() {
    private var mode = ""
    private val ref = "ympl:7:1000"
    private val tracks = List(135) { Track("ym:$it", "Row $it", "Studio", durationMs = 180_000) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val directory by lazy { File(targetContext.cacheDir, "test-import-recovery").apply { mkdirs() } }

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        mode = arguments?.getString("mode").orEmpty()
        start()
    }

    private fun backend(rows: List<Track>) = object : ImportBackend {
        override suspend fun resolve(raw: String) = error("resolve")
        override suspend fun album(ref: String) = error("album")
        override suspend fun playlist(ref: String) =
            PlaylistContents(ServicePlaylist(ref, "December", "Studio", null, rows.size), rows)
        override suspend fun order() = listOf(ServiceID.Ym)
        override suspend fun search(query: String, service: ServiceID) =
            if (query.contains("Twin")) listOf(Track("ym:900", "Twin", "Studio", durationMs = 180_000)) else emptyList()
    }

    override fun onStart() {
        val result = runCatching {
            runBlocking {
                withTimeout(120_000) {
                    when (mode) {
                        "write" -> write()
                        "resume" -> resume()
                        "preview" -> preview()
                        "travel" -> travel()
                        "drift" -> drift()
                        "calendar" -> calendar()
                        "storage" -> storage()
                        "sync-pair" -> checkPairedSync()
                        "sync" -> syncRows()
                        "grid" -> typeGrid()
                        "density" -> densityCheck()
                        "queue-recovery" -> checkQueueRecovery(directory)
                        "waveform" -> checkWaveform(context, directory)
                        "studio-library" -> checkStudioLibrary(directory)
                        "settings-transfer", "settings-reopen" -> {
                            // Instrumentation стартует в отдельном потоке до окончания Application.onCreate.
                            waitForIdleSync()
                            checkSettingsTransfer(targetContext, mode == "settings-reopen")
                        }
                        "home-reading" -> checkHomeReading(startActivitySync(Intent(targetContext, SonarActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
                        "eq-tones" -> checkEqTones()
                        "eq-effects" -> {
                            waitForIdleSync()
                            checkEqEffects(targetContext)
                        }
                        "eq-audition" -> {
                            startActivitySync(Intent(targetContext, SonarActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            checkEqAudition(targetContext)
                        }
                        "demo-queue", "demo-blend", "demo-return" -> {
                            startActivitySync(Intent(targetContext, SonarActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            checkDemoQueue(targetContext, mode)
                        }
                        "home-write", "home-restore" -> {
                            startActivitySync(Intent(targetContext, SonarActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            checkHomeRelaunch(targetContext, mode == "home-restore")
                        }
                        "queue-workspace" -> {
                            startActivitySync(Intent(targetContext, SonarActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            checkQueueWorkspace(targetContext)
                        }
                        "widget" -> checkWidgetHost(startActivitySync(Intent(targetContext, SonarActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
                        "social" -> checkSocial(directory)
                        "artist-portraits" -> checkFriendPortraits()
                        "lyrics-clock", "lyrics-text" -> checkLyricsScreen(
                            startActivitySync(Intent(targetContext, SonarActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)), mode == "lyrics-clock", directory,
                        )
                        "isolated-update" -> checkIsolatedUpdate(targetContext)
                        "source" -> {
                            startActivitySync(Intent(targetContext, SonarActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            checkSourceSwitch(targetContext)
                        }
                        "room-blend" -> {
                            startActivitySync(Intent(targetContext, SonarActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            checkRoomBlend()
                        }
                        "system-session", "system-fallback", "restored" -> {
                            startActivitySync(Intent(targetContext, SonarActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            checkTransport(targetContext, restoreOnly = mode == "restored", fallback = mode == "system-fallback")
                        }
                        "clip-editor" -> checkClipEditor(startActivitySync(Intent(targetContext, SonarActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SonarActivity)
                        "clip" -> {
                            startActivitySync(Intent(targetContext, SonarActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            checkTransitionClip(targetContext, directory)
                        }
                        else -> error("mode")
                    }
                }
            }
        }
        scope.cancel()
        val message = result.fold({ "PASS $it" }, { "FAIL ${it.javaClass.simpleName} ${it.stackTrace.firstOrNull()}" })
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("stream", message) })
    }

    private suspend fun write(): String {
        val cp = ImportCheckpoint(directory, "tester")
        val head = ImportHead(ServiceID.Ym, false, "December", "Studio", null, tracks.size, ref)
        val state = ImportState(head, tracks, tracks.mapIndexed { i, t ->
            if (i < 121) ImportStep(i, ImportStatus.Kept, t) else null
        })
        cp.record(ImportProgress(state = state, running = true))
        check(cp.load()?.completedPrefix() == 100)
        sendStatus(1, Bundle().apply { putString("stream", "CHECKPOINT 100 / 135") })
        delay(90_000)
        error("Process was not interrupted")
    }

    private suspend fun resume(): String {
        check(ImportCheckpoint(directory, "other").load() == null)
        val cp = ImportCheckpoint(directory, "tester")
        val snapshot = checkNotNull(cp.load())
        check(snapshot.completedPrefix() == 100 && snapshot.steps.drop(100).all { it == null })
        val changed = tracks.take(55) + tracks[90] + tracks.drop(56).reversed()
        val source = PlaylistImport.source(ref, backend(changed))
        check(snapshot.reconcile(source).restored?.completedPrefix() == 50)
        val importer = PlaylistImporter(backend(changed), scope)
        runOnMainSync { importer.recover(snapshot) }
        val result = importer.progress.first { !it.running }
        check(result.sourceChanged && result.summary.done)
        check(result.state.rows().tracks == changed.distinctBy { it.ref })
        check(result.state.rows(true).tracks == changed)
        cp.clear()
        check(cp.load() == null)
        return "100 -> 50, 134 distinct / 135 original order"
    }

    /** O07. Выбрать два списка с общим треком и подтвердить набор. Реальная сеть не используется. */
    // В режиме drift открыть настройку и нажать обе отметки, затем вернуть исходное время.
    private suspend fun drift(): String {
        val activity = startActivitySync(Intent(targetContext, SonarActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SonarActivity
        val source = Lyrics.build(listOf(0.0, 10.0, 40.0, 70.0).mapIndexed { i, at ->
            LyricLine(i, at, at + 4, "Row $i", emptyList())
        }, synced = true, source = "test")
        val provider = object : LyricsProviding {
            override suspend fun find(query: LyricsQuery) = source
        }
        val lyrics = LyricsStore(provider, LyricsCache(File(directory, "marks")), LyricsOffsets(emptyMap()) {},
            scope, offline = { false })
        val song = tracks.first()
        lyrics.load(song)
        check((lyrics.state.value as LyricsState.Found).original == source)
        val times = listOf(9.0, 12.0, 42.6).iterator()
        runOnMainSync {
            activity.setContent {
                SonarTheme { LyricsMenuSheet(song, lyrics, position = { times.next() }, onReload = {}, onDismiss = {}) }
            }
        }
        val adjusted = lyrics.state.first { it is LyricsState.Found && it.lyrics != source } as LyricsState.Found
        listOf(1.8, 12.0, 42.6, 73.2).forEachIndexed { i, expected ->
            check(kotlin.math.abs(adjusted.lyrics.lines[i].start - expected) < 0.00001)
        }
        lyrics.state.first { it is LyricsState.Found && it.lyrics == source }
        return "four corrected and reset"
    }

    /** Повтор песни в длинном списке. Сводка загрузок добавляет один элемент перед треками. */
    private suspend fun densityCheck(): String {
        val activity = startActivitySync(Intent(targetContext, SonarActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SonarActivity
        val tracks = List(300) { i ->
            Track("sc:${i % 7}", if (i % 2 == 0) "Цвет холодного неба" else "Zwischen den Häusern und den Gärten",
                "Северный берег · Nachthafen", durationMs = 234000)
        }
        val results = mutableListOf<String>()
        for (downloads in listOf(false, true)) {
            val setting = LibraryDensitySetting()
            val index = 143 + if (downloads) 3 else 2
            val state = androidx.compose.foundation.lazy.LazyListState(index, 6)
            val scale = if (downloads) 2f else 1f
            val px = activity.resources.displayMetrics.density
            runOnMainSync {
                activity.setContent {
                    SonarTheme {
                        androidx.compose.runtime.CompositionLocalProvider(
                            LocalLibraryDensity provides setting,
                            androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(px, scale),
                        ) {
                            com.folzy.sonar.features.library.TrackListScreen(
                                tracks, "Проверка", "", {}, null, null,
                                com.folzy.sonar.app.nav.PageEnv(androidx.compose.foundation.layout.PaddingValues(0.dp),
                                    Modifier.background(Theme.background), false, 0, {}),
                                { _, _ -> }, { _, _ -> null }, {}, removable = false, showDownloads = downloads,
                                listState = state,
                            )
                        }
                    }
                }
            }
            withTimeout(10000) { while (state.layoutInfo.visibleItemsInfo.isEmpty()) delay(50) }
            delay(500)
            val key = state.layoutInfo.visibleItemsInfo.first().key
            val sizes = mutableListOf<Int>()
            for (choice in listOf(LibraryDensity.Normal, LibraryDensity.Roomy, LibraryDensity.Compact, LibraryDensity.Normal)) {
                runOnMainSync { setting.select(choice) }
                delay(650)
                val first = state.layoutInfo.visibleItemsInfo.first()
                check(first.index == index && first.key == key && state.firstVisibleItemScrollOffset == 6) {
                    "$choice expected $index/$key/6, got ${first.index}/${first.key}/${state.firstVisibleItemScrollOffset}"
                }
                check(first.size >= (48 * px).toInt())
                sizes.add(first.size)
                if (scale == 2f && choice == LibraryDensity.Compact) delay(5000)
            }
            if (!downloads) check(sizes[1] > sizes[0] && sizes[0] > sizes[2])
            results.add("$scale / $key / $sizes")
        }
        return results.joinToString()
    }

    private suspend fun typeGrid(): String {
        val activity = startActivitySync(Intent(targetContext, SonarActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SonarActivity
        val tracks = listOf(
            Track("sc:301", "Вечерний рейс", "Северный берег", durationMs = 198000),
            Track("sc:302", "Цвет холодного неба", "Полдень", durationMs = 276000),
            Track("sc:303", "Zwischen den Häusern und den Gärten", "Nachthafen", durationMs = 234000),
        )
        val changes = kotlinx.coroutines.channels.Channel<Boolean>(2)
        val prefs = targetContext.getSharedPreferences("test_type_grid", 0)
        prefs.edit().clear().commit()
        val look = TypeGridSetting(prefs)
        runOnMainSync {
            activity.setContent {
                SonarTheme {
                    androidx.compose.runtime.CompositionLocalProvider(LocalTypeGrid provides look) {
                        Column(Modifier.fillMaxSize().background(Theme.background)
                            .padding(horizontal = 20.dp, vertical = 48.dp),
                            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
                            ToggleRow(com.folzy.sonar.R.drawable.ic_grid, "Крупный шрифт и плотная сетка", null,
                                look.enabled, { look.select(it); changes.trySend(it) })
                            TypeGridShelf(148.dp, 12.dp) { side, gap ->
                                androidx.compose.foundation.layout.Row(
                                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(gap)) {
                                    for (item in tracks.take(if (look.enabled) 3 else 2)) {
                                        MosaicCard(item.title, item.artist, emptyList(), {}, side = side)
                                    }
                                }
                            }
                            if (look.enabled) PlayerTitleBlock(tracks.first(), false, {}, titleSize = TypeGrid.titleSize(350f, 1f))
                            else PlayerTitleBlock(tracks.first(), false, {})
                            for (track in tracks) TrackRow(track, {}, dense = look.enabled)
                        }
                    }
                }
            }
        }
        check(changes.receive() && TypeGridSetting(prefs).enabled)
        check(!changes.receive() && !TypeGridSetting(prefs).enabled)
        delay(1800)
        return "grid toggled and restored"
    }

    private suspend fun syncRows(): String {
        val activity = startActivitySync(Intent(targetContext, SonarActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SonarActivity
        val status = androidx.compose.runtime.mutableStateOf(SyncStatus(libraryPending = 7, playsPending = 3))
        val sends = kotlinx.coroutines.channels.Channel<SyncEngine.PendingGroup?>(4)
        runOnMainSync {
            activity.setContent {
                SonarTheme {
                    Column(Modifier.fillMaxSize().background(Theme.background).padding(24.dp)) {
                        AccountSyncRows(status.value, false) { sends.trySend(it) }
                    }
                }
            }
        }
        check(sends.receive() == null)
        runOnMainSync {
            status.value = status.value.copy(lastSyncAt = 1_700_000_000_000, target = "server", lastError = "test-response-must-not-appear")
        }
        for (group in listOf(SyncEngine.PendingGroup.Library, SyncEngine.PendingGroup.Plays)) {
            check(sends.receive() == group)
            runOnMainSync { status.value = status.value.copy(syncing = true) }
            delay(4500)
            check(sends.tryReceive().isFailure)
            runOnMainSync {
                status.value = status.value.copy(syncing = false, lastError = null, libraryPending = 0,
                    playsPending = if (group == SyncEngine.PendingGroup.Library) 3 else 0)
            }
        }
        delay(3000)
        return "full, library, plays"
    }

    private suspend fun storage(): String {
        val activity = startActivitySync(Intent(targetContext, SonarActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SonarActivity
        val root = java.nio.file.Files.createTempDirectory(directory.toPath(), "audio").toFile()
        try {
            val saved = root.resolve("saved").apply { mkdir() }
            val wave = root.resolve("wave").apply { mkdir() }
            val blend = root.resolve("blend").apply { mkdir() }
            fun File.put(name: String, mb: Int) = resolve("$name.mp3").apply { writeBytes(ByteArray(mb * 1_000_000)) }
            val original = saved.put("keep", 5)
            // Жёсткие ссылки проверяет AudioStorageTest. Android запрещает их создание приложению.
            wave.put("auto", 1)
            for (i in 1..4) blend.put(BlendAnalysisFiles.stem("sc:$i"), 2)
            val files = AudioStorage(saved, wave, blend, { setOf("sc:1", "sc:2") })
            val owner = SonarApp.account.ownerGeneration.value
            StitchReaders.reading("sc:3") {
                val preview = files.snapshot()
                check(preview.bytes == 14_000_000L && preview.available == 2_000_000L)
                runOnMainSync {
                    activity.setContent {
                        SonarTheme {
                            Column(
                                Modifier.fillMaxSize().background(Theme.background).padding(24.dp)
                            ) { AudioStorageRows(files, owner, Unit, 1) }
                        }
                    }
                }
                while (preview.candidates.keys.single().exists()) kotlinx.coroutines.delay(150)
                val after = files.snapshot()
                check(after.bytes == 12_000_000L && after.available == 0L && original.canRead())
                kotlinx.coroutines.delay(3000)
            }
            return "storage 14 MB minus 2 MB"
        } finally {
            root.deleteRecursively()
        }
    }

    private suspend fun calendar(): String {
        val activity = startActivitySync(Intent(targetContext, SonarActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SonarActivity
        val log = PlayLog(File.createTempFile("journal", ".json", directory).apply { delete() })
        val store = PlaylistStore(File.createTempFile("returns", ".json", directory).apply { delete() })
        val now = System.currentTimeMillis() - 10_000
        fun play(index: Int, from: Long, to: Long) {
            val start = now + from * 1000
            log.started(tracks[index], start, ((to - from) * 1000).toInt(), listOf(PlaySpan(start, now + to * 1000)))
        }
        play(1, -3500000, -3499900)
        play(1, -3200, -3100)
        play(2, -160, -70)
        play(3, -76, 0)
        val hidden = mutableSetOf<String>()
        val owner = SonarApp.account.ownerGeneration.value
        runOnMainSync {
            activity.setContent {
                SonarTheme {
                    val env = PageEnv(PaddingValues(vertical = 44.dp), Modifier.fillMaxSize().background(Theme.background), true, 0) {}
                    ListeningCalendar(env, owner, log, store, hidden::add) {}
                }
            }
        }
        val saved = store.playlists.first { it.isNotEmpty() }.single()
        check(saved.id in hidden && saved.tracks.map { it.ref } == listOf(tracks[1].ref))
        return "private return list"
    }

    private suspend fun travel(): String {
        val activity = startActivitySync(Intent(targetContext, SonarActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SonarActivity
        val lists = PlaylistStore(File.createTempFile("travel", ".json", directory).apply { delete() })
        val sample = tracks.take(3).map { it.copy(coverUrl = "https://cover.invalid/" + it.ref) }
        lists.create("December A", sample.take(2))
        lists.create("December B", sample.takeLast(2))
        val fetcher = object : DownloadFetcher {
            override suspend fun source(track: Track) = error("unexpected lookup")
            override suspend fun fetch(url: String, destination: File, progress: (Double) -> Unit) = error("unexpected network")
        }
        val owner = SonarApp.account.ownerGeneration.value
        val store = DownloadStore(fetcher, File(directory, "travel"), scope, mayStart = { false }, isOffline = { false })
        store.load()
        check(store.states.value.isEmpty())
        runOnMainSync {
            activity.setContent {
                SonarTheme {
                    Column(Modifier.fillMaxSize().background(Theme.background).padding(vertical = 44.dp)) {
                        PlaylistPack(owner, false, store, lists)
                    }
                }
            }
        }
        val pending = store.states.first { it.isNotEmpty() }
        check(pending.keys == sample.map { it.ref }.toSet())
        check(store.downloaded.value.isEmpty())
        return "3 unique in queue, no transfer"
    }

    private suspend fun preview(): String {
        val activity = startActivitySync(Intent(targetContext, SonarActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SonarActivity
        val twin = Track("sp:11", "Twin", "Studio", durationMs = 180_000)
        val rows = listOf(tracks[1], tracks[2], tracks[1], twin, twin.copy(ref = "sp:12"), twin.copy(ref = "sp:13", title = "Missing"))
        val session = ImportSession(backend(rows), scope)
        val store = PlaylistStore(File.createTempFile("lists", ".json", directory).apply { delete() })
        val owner = SonarApp.account.ownerGeneration.value
        runOnMainSync {
            session.start("https://music.yandex.ru/users/7/playlists/1000")
            activity.setContent {
                SonarTheme {
                    val env = PageEnv(PaddingValues(vertical = 44.dp), Modifier.fillMaxSize().background(Theme.background), true, 0) {}
                    ImportScreen(session, owner, store, env, { _, _ -> }, {})
                }
            }
        }
        val progress = session.importer.progress.first { !it.running }
        val plan = progress.state.rows(true)
        check(plan.ambiguous == setOf(4) && plan.repeats.keys == setOf(2,4) && progress.summary.missing == listOf(5))
        val id = checkNotNull(session.importer.progress.first { it.saved != null }.saved).id
        val list = checkNotNull(store.playlist(id))
        check(list.tracks == plan.tracks)
        val changed = list.tracks[1].copy(title = "Manual edit")
        val extra = tracks[44]
        store.applySynced(listOf(list.copy(tracks = list.tracks.toMutableList().apply { set(1, changed) })))
        store.add(listOf(extra), id, atStart = false)
        val undo = checkNotNull(store.importUndo(id))
        check(undo.conflicts == listOf(changed))
        val confirm = CompletableDeferred<Boolean>()
        runOnMainSync {
            activity.setContent {
                SonarTheme {
                    ImportUndoDialog(undo, { confirm.complete(false) }, { confirm.complete(store.undoImport(undo)) })
                }
            }
        }
        check(confirm.await())
        check(store.playlist(id)?.tracks == listOf(changed, extra))
        return "4 applied, 1 ambiguity, 1 missing, intentional repeat, edit and manual addition retained"
    }
}
