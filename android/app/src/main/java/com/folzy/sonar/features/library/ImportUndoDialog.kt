package com.folzy.sonar.features.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.storage.ImportUndo
import com.folzy.sonar.ui.components.DialogButton
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

@Composable
internal fun ImportUndoDialog(preview: ImportUndo, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Theme.raisedHigh,
        title = { Text(t("Отменить импорт?"), style = TypeScale.sub.style(), color = Theme.text) },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
                item {
                    Text(
                        if (preview.removesPlaylist) t("Треки останутся в Любимых и сервисах — удалится только список")
                        else t("Из плейлиста исчезнут только песни из этого импорта."),
                        style = TypeScale.body.style(),
                        color = Theme.text,
                    )
                }
                if (preview.conflicts.isNotEmpty()) {
                    item { Text(t("В плейлисте есть ручные правки"), style = TypeScale.body.style(), color = Theme.text) }
                    items(preview.conflicts) { track ->
                        Column {
                            Text(track.title, style = TypeScale.body.style(), color = Theme.text)
                            Text(track.artist, style = TypeScale.small.style(), color = Theme.textSecondary)
                        }
                    }
                }
            }
        },
        dismissButton = { DialogButton(t("Отмена"), onDismiss) },
        confirmButton = { DialogButton(t("Отменить импорт"), onConfirm, destructive = true) },
    )
}
