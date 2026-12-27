package com.folzy.sonar.core.importer

import android.content.Context
import android.provider.Settings
import androidx.media3.common.Player
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.LibraryDB
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** TRIAL23. Только тестовый AVD с синтетической очередью. Подменяется выдача URL, а декодер и очередь штатные. */
internal suspend fun checkSourceSwitch(context: Context): String = withContext(Dispatchers.Main) {
    check(android.os.Build.MODEL.contains("sdk", ignoreCase = true))
    check(Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    val state = PlaybackService.state
    val before = state.first { it.fromSnapshot && it.current != null }
    val ref = checkNotNull(before.current).ref
    check(!before.isPlaying && SonarApp.offline.isOn && SonarApp.account.user == null &&
        before.context == "Studio 90" && before.queue.all {
            it.ref.matches(Regex("sc:studio[0-9]+")) && SonarApp.offline.isAvailable(it.ref)
        } && before.queue.count { it.ref == ref } == 1)
    val service = checkNotNull(PlaybackCommands.handoffService())
    val library = SonarApp.library
    suspend fun awaitSaved(expected: ServiceID?) = withContext(Dispatchers.IO) {
        withTimeout(10_000) {
            checkNotNull(LibraryDB.open(context)).use { db ->
                while (checkNotNull(db.load()).rows.sources[ref] != expected?.raw) delay(40)
            }
        }
    }
    // При остановке старого теста до сброса на диске может остаться последнее тестовое назначение.
    check(library.source(ref) in setOf(null, ServiceID.Ym, ServiceID.Yt))
    library.rememberSource(null, ref)
    awaitSaved(null)
    val download = withContext(Dispatchers.IO) { checkNotNull(SonarApp.downloads.localFile(ref)) }
    val latest = withContext(Dispatchers.IO) {
        download.copyTo(File.createTempFile("source-", ".wav", context.cacheDir), overwrite = true)
    }
    val oldResolve = PlaybackService.resolve
    val pending = List(3) { CompletableDeferred<Unit>() }
    val entered = List(3) { CompletableDeferred<Unit>() }
    val returned = List(3) { CompletableDeferred<Unit>() }
    val calls = mutableListOf<ServiceID?>()
    fun mounted() = service.exo.currentMediaItem?.localConfiguration?.uri?.path
    fun choose(source: ServiceID) {
        library.rememberSource(source, ref)
        PlaybackCommands.sourceChanged(ref)
    }
    suspend fun ready(file: File, ms: Long) {
        withTimeout(15_000) {
            while (service.loading || service.exo.playbackState != Player.STATE_READY ||
                mounted() != file.absolutePath) delay(25)
        }
        check(!service.isWantingToPlay() && !service.exo.isPlaying && abs(service.snapshotPositionMs() - ms) < 200L)
        check(service.currentTrack?.ref == ref && state.value.pos == before.pos && state.value.queue == before.queue)
    }
    try {
        PlaybackService.resolve = { track, _, _, _ ->
            check(track.ref == ref)
            val i = calls.size
            calls += library.source(ref)
            entered[i].complete(Unit)
            withContext(NonCancellable) { pending[i].await() }
            returned[i].complete(Unit)
            if (i == 1) StreamSource.File(latest.toURI().toString(), "PCM")
            else StreamSource.File("https://127.0.0.1:1/expired", "Expired")
        }
        // Радиомодули отключены. Меняем только флаг в памяти, без сохранения сетевого режима.
        OfflineFlag.set(false)
        service.seek(3_000L)
        service.toggle()
        choose(ServiceID.Ym)
        withTimeout(5_000) { entered[0].await() }
        service.seek(7_300L)
        service.pause()
        check(service.loading && !service.isWantingToPlay() && service.snapshotPositionMs() == 7_300L)
        choose(ServiceID.Yt)
        withTimeout(5_000) { entered[1].await() }
        pending[1].complete(Unit)
        ready(latest, 7_300L)
        pending[0].complete(Unit)
        withTimeout(5_000) { returned[0].await() }
        ready(latest, 7_300L)
        check(library.source(ref) == ServiceID.Yt)
        choose(ServiceID.Ym)
        withTimeout(5_000) { entered[2].await() }
        service.seek(11_000L)
        service.pause()
        OfflineFlag.set(true)
        ready(download, 11_000L)
        pending[2].complete(Unit)
        withTimeout(5_000) { returned[2].await() }
        delay(300)
        ready(download, 11_000L)
        check(calls == listOf(ServiceID.Ym, ServiceID.Yt, ServiceID.Ym) && library.source(ref) == ServiceID.Ym) { "$calls" }
        awaitSaved(ServiceID.Ym)
        "TRIAL23 $calls delayed=2 paused=7300 offline=11000 disk=true position=true saved=true"
    } finally {
        withContext(NonCancellable) {
            PlaybackService.resolve = oldResolve
            service.pause()
            OfflineFlag.set(true)
            pending.forEach { it.complete(Unit) }
            library.rememberSource(null, ref)
            service.seek(before.positionMs)
            service.flushSnapshot()
            val saved = CompletableDeferred<Unit>()
            SonarApp.playbackSnapshots.enqueue { saved.complete(Unit) }
            saved.await()
            awaitSaved(null)
            latest.delete()
        }
    }
}
