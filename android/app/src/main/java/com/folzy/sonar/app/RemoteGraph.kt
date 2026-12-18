package com.folzy.sonar.app

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.os.Build
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.downloads.DownloadStore
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.remote.DownloadPCFileSink
import com.folzy.sonar.core.remote.LANSyncTransport
import com.folzy.sonar.core.remote.NsdRemoteBrowser
import com.folzy.sonar.core.remote.PCFileSource
import com.folzy.sonar.core.remote.PCFileTransfer
import com.folzy.sonar.core.remote.PCFileChunk
import com.folzy.sonar.core.remote.PCFilePage
import com.folzy.sonar.core.remote.RemoteBrowserFactory
import com.folzy.sonar.core.remote.RemoteConnector
import com.folzy.sonar.core.remote.RemoteController
import com.folzy.sonar.core.remote.RemotePC
import com.folzy.sonar.core.remote.RemoteSyncError
import com.folzy.sonar.core.remote.RemoteSyncPC
import com.folzy.sonar.core.remote.RemoteVault
import com.folzy.sonar.core.remote.SocketRemoteConnector
import com.folzy.sonar.core.remote.SyncTarget
import com.folzy.sonar.core.remote.WifiSocketFactory
import com.folzy.sonar.core.storage.KeystoreSecretStore
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.sync.SyncTransport
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackForwarder
import com.folzy.sonar.playback.PlaybackService
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Пульт ПК и Wi‑Fi: всё, что создаёт объекты ядра `core/remote` и связывает их с приложением. Вынесено из `SonarApp`, чтобы тот
 * не рос. Как на iPhone (`RemoteControl.shared`, `PCFileTransfer.shared`) пульт живёт сам по себе: выход из аккаунта его не
 * трогает — ключи привязки и «ПК для синка» остаются (`RemoteVault`), а связь с ПК держится, пока её не закроет человек.
 * `init` зовёт `SonarApp.onCreate`; до него обращаться к полям нельзя.
 */
object RemoteGraph {
    private class Parts(
        val controller: RemoteController,
        val vault: RemoteVault,
        val connector: RemoteConnector,
        val browserFactory: RemoteBrowserFactory,
        val deviceName: () -> String,
        val pcFiles: PCFileTransfer,
        val scope: CoroutineScope,
    )

    @Volatile
    private var graph: Parts? = null

    private fun parts(): Parts = checkNotNull(graph) { "RemoteGraph.init ещё не вызван" }

    /** Пульт: «Где играть», код / QR, управление Sonar на ПК. */
    val controller: RemoteController get() = parts().controller

    /** Ключи привязки к ПК, «ПК для синка». */
    val vault: RemoteVault get() = parts().vault

    /** «Забрать скачанное с ПК»: прогресс — `pcFiles.state`, запуск — [startPCFiles]. */
    val pcFiles: PCFileTransfer get() = parts().pcFiles

    /**
     * [notice] — всплывающая строка (тост). Остальное по умолчанию берётся у приложения: плеер, загрузки и синк. Звать один раз,
     * в `Application.onCreate`: Keystore и сеть здесь не трогаются, ключи греются на IO.
     */
    fun init(
        app: Application,
        notice: (String) -> Unit,
        downloads: () -> DownloadStore = { SonarApp.downloads },
        isLocalPlaying: () -> Boolean = { PlaybackService.state.value.isPlaying },
        pauseLocal: () -> Unit = { PlaybackService.commands.pause() },
        onPaired: () -> Unit = { SonarApp.sync.start() },
    ) {
        if (graph != null) return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val manager = app.getSystemService(Context.NSD_SERVICE) as NsdManager
        // пульт и синк идут по Wi‑Fi, даже когда главная сеть — сотовая
        val connectivity = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val connector = SocketRemoteConnector(WifiSocketFactory(connectivity))
        val browserFactory = RemoteBrowserFactory { NsdRemoteBrowser(manager) }
        // свои файл и ключ в Keystore: выход из аккаунта и `MusicCore` их не стирают, как Связку `sonar.remote` на iPhone
        val vault = RemoteVault(KeystoreSecretStore(app, prefsName = SECRETS_PREFS, keyAlias = SECRETS_KEY))
        val deviceName = { Build.MODEL.orEmpty() }
        val controller = RemoteController(
            scope = scope,
            connector = connector,
            browserFactory = browserFactory,
            vault = vault,
            deviceName = deviceName,
            notice = notice,
            isLocalPlaying = isLocalPlaying,
            pauseLocal = pauseLocal,
            // `SyncService.start` открывает базу и читает журнал — не на потоке связи
            onPaired = { scope.launch { onPaired() } },
        )
        val parts = File(app.cacheDir, PARTS_DIR)
        val pcFiles = PCFileTransfer(DownloadPCFileSink(downloads()), parts)
        graph = Parts(controller, vault, connector, browserFactory, deviceName, pcFiles, scope)
        PlaybackCommands.forwarder = ControllerForwarder(controller)
        // первое чтение Keystore — десятки миллисекунд: прогреваем до того, как экран попросит ключ на главном потоке
        scope.launch { vault.deviceId() }
    }

    /** Sonar вышел на передний план: связь с выбранным ПК могла оборваться, пока приложение спало. */
    fun appForeground() {
        if (graph != null) controller.reconnectIfNeeded()
    }

    /**
     * Синк с ПК по Wi‑Fi, если сервер Sonar недоступен, а ПК выбран для синка и ключ есть; иначе `null` — тогда
     * `SonarApp` отдаёт сервер (или никого). Зовут с фонового потока: читает Keystore.
     */
    fun syncTransportOrNull(serverReady: Boolean): SyncTransport? {
        val parts = graph ?: return null
        val pcId = lanPcId(serverReady, OfflineFlag.isOn, parts.vault::syncPC, parts.vault::hasKey) ?: return null
        return lanTransport(
            pcId = pcId,
            vault = parts.vault,
            connector = parts.connector,
            browserFactory = parts.browserFactory,
            deviceName = parts.deviceName,
            known = { knownPC(pcId) },
        )
    }

    /** Забрать с ПК, привязанного пультом, всё скачанное, чего нет на телефоне. Работает в своём потоке, экран не держит. */
    fun startPCFiles() {
        val parts = graph ?: return
        // занимаем передачу до запуска корутины: второе нажатие подряд не соберёт второй источник
        if (!parts.pcFiles.claim()) return
        parts.scope.launch {
            val source = try {
                val pcId = parts.vault.syncPC()?.id
                pcId?.let {
                    lanTransport(it, parts.vault, parts.connector, parts.browserFactory, parts.deviceName, known = { knownPC(it) })
                } ?: NotPairedSource
            } catch (error: Throwable) {
                parts.pcFiles.release()
                throw error
            }
            parts.pcFiles.runClaimed(source)
        }
    }

    /** ПК, к которому пульт уже подключён или которого уже нашёл поиск: искать его в сети заново не нужно. */
    private fun knownPC(pcId: String): RemotePC? {
        val ui = controller.ui.value
        return ui.target?.takeIf { it.id == pcId } ?: ui.pcs.firstOrNull { it.id == pcId }
    }

    private const val SECRETS_PREFS = "sonar_remote"
    private const val SECRETS_KEY = "sonar_remote_key"
    private const val PARTS_DIR = "pc-files"
}

/** Пульт для плеера (`PlaybackCommands.forwarder`): пересылка списков, очереди и волны — `RemoteController.forward*`. */
internal class ControllerForwarder(private val controller: RemoteController) : PlaybackForwarder {
    override val isActive: Boolean get() = controller.ui.value.isActive

    override fun forward(list: List<Track>, index: Int): Boolean = controller.forward(list, index)

    override fun forwardEnqueue(track: Track, next: Boolean): Boolean = controller.forwardEnqueue(track, next)

    override fun forwardAppend(tracks: List<Track>): Boolean = controller.forwardAppend(tracks)

    override fun forwardWave(): Boolean = controller.forwardWave()
}

/**
 * С кем синкаться по Wi‑Fi: id ПК, только если выбор `SyncTarget.choose` — ПК (сервер главнее, офлайн — никого). «ПК для синка»
 * ([pc]) читается из Keystore, поэтому спрашиваем его, только когда сервер и офлайн не решили всё раньше.
 */
internal fun lanPcId(serverReady: Boolean, offline: Boolean, pc: () -> RemoteSyncPC?, hasKey: (String) -> Boolean): String? {
    val syncPC = if (serverReady || offline) null else pc()
    return (SyncTarget.choose(serverReady, offline, syncPC, hasKey) as? SyncTarget.Lan)?.pcId
}

/** Обмен с ПК [pcId]; ключ пропал между выбором и сборкой — `null`. `not_paired` от ПК — ключ и «ПК для синка» забываются. */
internal fun lanTransport(
    pcId: String,
    vault: RemoteVault,
    connector: RemoteConnector,
    browserFactory: RemoteBrowserFactory,
    deviceName: () -> String,
    known: () -> RemotePC?,
): LANSyncTransport? {
    val key = vault.key(pcId) ?: return null
    return LANSyncTransport(
        pcId = pcId,
        key = key,
        device = vault.device(deviceName()),
        known = known(),
        connector = connector,
        browserFactory = browserFactory,
        onUnpaired = { vault.forget(pcId) },
    )
}

/** ПК не привязан или ключ пропал: `PCFileTransfer.run` покажет ту же ошибку, что и iPhone («телефон не привязан»). */
private object NotPairedSource : PCFileSource {
    override suspend fun fileList(from: Int): PCFilePage = throw RemoteSyncError.Refused("not_paired")

    override suspend fun fileChunk(ref: String, offset: Long): PCFileChunk = throw RemoteSyncError.Refused("not_paired")

    override fun close() = Unit
}
