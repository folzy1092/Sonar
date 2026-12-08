package com.folzy.sonar.features.offline

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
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
fun DownloadAllButton(tracks: List<Track>, modifier: Modifier = Modifier) {
    val offline by SonarApp.offline.state.collectAsState()
    if (offline || tracks.isEmpty()) return
    val context = LocalContext.current
    val settings = rememberDownloadSettings()
    val store = SonarApp.downloads
    var asking by remember { mutableStateOf<DownloadPlan.Batch?>(null) }

    fun start(list: List<Track>) {
        store.download(list)
        toast(context, DownloadAllLogic.startedToast(list.size))
    }

    CircleButton(
        icon = R.drawable.ic_download,
        contentDescription = t("Скачать всё"),
        onClick = {
            val plan = DownloadAllLogic.plan(tracks, store::isDownloaded, store::isQueued, settings.quality, DownloadPlan.freeBytes(store.directory))
            when (plan) {
                is DownloadAllPlan.Start -> start(plan.tracks)
                is DownloadAllPlan.Confirm -> asking = plan.batch
                else -> DownloadAllLogic.toast(plan)?.let { toast(context, it) }
            }
        },
        modifier = modifier,
        size = Ctl.l,
    )
    asking?.let { batch ->
        ConfirmDialog(
            title = t("Скачать всё?"),
            message = DownloadAllLogic.confirmMessage(batch),
            confirmLabel = t("Скачать"),
            onConfirm = {
                asking = null
                start(batch.tracks)
            },
            onDismiss = { asking = null },
        )
    }
}
