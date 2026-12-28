package com.folzy.sonar.features.offline

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.derivedStateOf
import com.folzy.sonar.core.downloads.DownloadState
import com.folzy.sonar.ui.components.HintCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.downloads.DownloadPlan
import com.folzy.sonar.core.downloads.DownloadSettings
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.theme.Ctl

// «Скачать всё» у плейлиста, альбома и Любимых (`downloadAll` / `startDownloads` в `PlaylistScreen` iPhone): всё, чего ещё
// нет на телефоне, встаёт в очередь; много или тяжело — сначала подтверждение с размером и числом треков. Правила пачки —
// `DownloadAllLogic`. В офлайне кнопки нет (качать нечем), как `canDownload` iPhone.

/** Настройки «Скачать» (качество, Wi-Fi, лимит) — их держит приложение; в companion `SonarApp` их нет. */
@Composable
internal fun rememberDownloadSettings(): DownloadSettings {
    val context = LocalContext.current
    return remember(context) { (context.applicationContext as SonarApp).downloadSettings }
}

internal fun toast(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

/** Круглая кнопка «Скачать всё» в ряду действий списка. Не рисуется в офлайне и у пустого списка. */
@Composable
fun DownloadAllButton(tracks: List<Track>, modifier: Modifier = Modifier, valid: (() -> Boolean)? = null) {
    val offline by SonarApp.offline.state.collectAsState()
    if (offline || tracks.isEmpty()) return
    DownloadAction(tracks, false, valid) { submit ->
        CircleButton(
            icon = R.drawable.ic_download,
            contentDescription = t("Скачать всё"),
            onClick = submit,
            modifier = modifier,
            size = Ctl.l,
        )
    }
}

@Composable
internal fun downloadProblem(ref: String): String? {
    val states = SonarApp.downloads.states.collectAsState()
    val reason by remember(ref, states) { derivedStateOf { (states.value[ref] as? DownloadState.Failed)?.reason } }
    return reason
}

@Composable
internal fun DownloadReport(tracks: List<Track>, modifier: Modifier = Modifier, valid: (() -> Boolean)? = null) {
    if (tracks.isEmpty()) return
    val store = SonarApp.downloads
    val offline by SonarApp.offline.state.collectAsState()
    val app = LocalContext.current.applicationContext as SonarApp
    val network by app.networkStatus.state.collectAsState()
    val downloaded by store.downloaded.collectAsState()
    val states = store.states.collectAsState()
    val ready by produceState<Set<String>>(emptySet(), tracks, downloaded) {
        // При завершении пачки не перечитываем каталог на каждую публикацию.
        delay(150)
        value = withContext(Dispatchers.IO) {
            tracks.asSequence().map { it.ref }.distinct().filter { store.localFile(it) != null }.toSet()
        }
    }
    val kinds by remember(states) { derivedStateOf {
        states.value.mapValues { (_, state) -> if (state is DownloadState.Downloading) DownloadState.Downloading(0.0) else state }
    } }
    val summary = remember(tracks, ready, kinds) { DownloadAllLogic.summary(tracks, ready, kinds) }
    if (summary.ready + summary.active + summary.queued + summary.failed.size == 0) return
    val paused by store.paused.collectAsState()
    val text = summary.text(app.downloadSettings.wifiOnly && !network.isUnmetered && store.waitingForWifi, offline, paused)
    if (summary.failed.isEmpty() || offline) {
        HintCard(R.drawable.ic_download, text, modifier)
    } else {
        DownloadAction(summary.failed, true, valid) { submit ->
            HintCard(R.drawable.ic_download, text, modifier, t("Повторить неудачные"), submit)
        }
    }
}

@Composable
private fun DownloadAction(tracks: List<Track>, onlyFailed: Boolean, valid: (() -> Boolean)?, content: @Composable (() -> Unit) -> Unit) {
    val context = LocalContext.current
    val settings = rememberDownloadSettings()
    val store = SonarApp.downloads
    val scope = rememberCoroutineScope()
    val app = context.applicationContext as SonarApp
    val generation by app.accountStore.ownerGeneration.collectAsState()
    val owner = generation
    var asking by remember(owner, valid) { mutableStateOf<DownloadPlan.Batch?>(null) }
    var busy by remember(owner) { mutableStateOf(false) }

    suspend fun start(list: List<Track>) {
        val count = withContext(Dispatchers.IO) {
            if (owner != app.accountStore.ownerGeneration.value || valid?.invoke() == false || SonarApp.offline.isOn) return@withContext 0
            val pending = if (onlyFailed) list.filter { store.isFailed(it.ref) } else list
            store.enqueueReviewed(pending, owner).also { store.resume() }
        }
        if (count > 0) toast(context, DownloadAllLogic.startedToast(count))
    }

    content {
        if (!busy && asking == null) {
            busy = true
            scope.launch {
                try {
                    val plan = withContext(Dispatchers.IO) {
                        store.load()
                        val list = if (onlyFailed) tracks.filter { store.isFailed(it.ref) } else tracks
                        if (list.isEmpty()) return@withContext null
                        DownloadAllLogic.plan(list, { store.localFile(it) != null }, store::isQueued,
                            settings.quality, DownloadPlan.freeBytes(store.directory))
                    }
                    if (owner != app.accountStore.ownerGeneration.value || plan == null || valid?.invoke() == false) return@launch
                    when (plan) {
                        is DownloadAllPlan.Start -> start(plan.tracks)
                        is DownloadAllPlan.Confirm -> asking = plan.batch
                        else -> DownloadAllLogic.toast(plan)?.let { toast(context, it) }
                    }
                } finally {
                    busy = false
                }
            }
        }
    }
    asking?.let { batch ->
        ConfirmDialog(
            title = if (onlyFailed) t("Повторить неудачные") else t("Скачать всё?"),
            message = DownloadAllLogic.confirmMessage(batch),
            confirmLabel = t("Скачать"),
            onConfirm = {
                asking = null
                scope.launch { start(batch.tracks) }
            },
            onDismiss = { asking = null },
        )
    }
}
