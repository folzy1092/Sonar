package com.folzy.sonar.features.player

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.folzy.sonar.app.RemoteGraph
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.remote.RemoteSyncPC
import com.folzy.sonar.ui.theme.Theme

// «Где играть» → «Скачанное с ПК» — порт `PCFilesCard` iPhone (`ios/Sonar/Features/Player/PCFilesCard.swift`): забрать по Wi‑Fi то,
// что скачано на привязанном пультом ПК (`PCFileTransfer`). Видна, пока телефон привязан к ПК, — синк при этом может идти и
// через сервер. **Менять в обоих местах: iOS, Android.**

@Composable
fun PCFilesCard(pc: RemoteSyncPC, modifier: Modifier = Modifier) {
    val state by RemoteGraph.pcFiles.state.collectAsState()
    DeviceCard(
        title = PCFilesCardLogic.title(pc),
        note = t("Треки, скачанные на ПК, лягут в «Скачанное» и будут играть без сети. Если оборвётся, продолжим с того же места."),
        modifier = modifier,
    ) {
        DeviceCardRow(
            status = PCFilesCardLogic.status(state),
            isError = PCFilesCardLogic.isError(state),
            buttonTitle = t("Забрать"),
            busy = state.running,
            onClick = { RemoteGraph.startPCFiles() },
        )
        if (PCFilesCardLogic.showsProgress(state)) {
            LinearProgressIndicator(
                progress = { PCFilesCardLogic.progress(state) },
                modifier = Modifier.fillMaxWidth(),
                color = Theme.accent,
                trackColor = Theme.text.copy(alpha = TRACK_ALPHA),
            )
        }
    }
}

private const val TRACK_ALPHA = 0.12f
