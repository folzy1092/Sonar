package com.folzy.sonar.features.library

import androidx.compose.runtime.Composable
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.storage.PlaylistCopySize
import com.folzy.sonar.ui.components.ConfirmDialog

@Composable
internal fun PlaylistCopyConfirmation(name: String, size: PlaylistCopySize, onDecision: (Boolean) -> Unit) {
    val counts = mapOf("n" to size.count.toString(), "total" to size.total.toString())
    ConfirmDialog(
        title = t("Добавить первые {n} треков из {total}?", counts),
        message = name.take(100) + "\n" + t("В новый плейлист помещается до {n} треков", mapOf("n" to size.count.toString())),
        confirmLabel = t("Создать плейлист"),
        onConfirm = { onDecision(true) },
        onDismiss = { onDecision(false) },
    )
}
