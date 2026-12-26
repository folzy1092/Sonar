package com.folzy.sonar.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.LaunchedEffect
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Диалоги экранов — аналоги `.alert` iPhone: подтверждение (удалить плейлист) и ввод названия (новый, переименовать).

@Composable
private fun DialogText(text: String, color: Color, weight: FontWeight? = null) {
    Text(text = text, style = TypeScale.body.style(weight), color = color)
}

@Composable
internal fun DialogButton(label: String, onClick: () -> Unit, destructive: Boolean = false, enabled: Boolean = true) {
    TextButton(onClick = onClick, enabled = enabled) {
        Text(
            text = label,
            style = TypeScale.body.style(FontWeight.SemiBold),
            color = when {
                !enabled -> Theme.textTertiary
                destructive -> Theme.danger
                else -> Theme.accent
            },
        )
    }
}

/** Подтверждение: «Отмена» и действие; [destructive] — действие красным. */
@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = false,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Theme.raisedHigh,
        title = { DialogText(title, Theme.text, FontWeight.SemiBold) },
        text = { DialogText(message, Theme.textSecondary) },
        dismissButton = { DialogButton(t("Отмена"), onDismiss) },
        confirmButton = { DialogButton(confirmLabel, onConfirm, destructive = destructive) },
    )
}

/**
 * Ввод названия. Пустое имя подтвердить нельзя; поле с первого кадра в фокусе, текст выделен — как поле алерта iPhone.
 */
@Composable
fun NameDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    message: String? = null,
) {
    var value by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length)))
    }
    val requester = remember { FocusRequester() }
    LaunchedEffect(Unit) { requester.requestFocus() }
    val ready = value.text.isNotBlank()
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Theme.raisedHigh,
        title = { DialogText(title, Theme.text, FontWeight.SemiBold) },
        text = {
            Column {
                if (message != null) {
                    Text(message, style = TypeScale.small.style(), color = Theme.textSecondary)
                }
                TextField(
                    value = value,
                    onValueChange = { value = it },
                    singleLine = true,
                    placeholder = { Text(t("Название"), style = TypeScale.body.style(), color = Theme.textTertiary) },
                    textStyle = TypeScale.body.style().copy(color = Theme.text),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Theme.raised,
                        unfocusedContainerColor = Theme.raised,
                        focusedIndicatorColor = Theme.accent,
                        unfocusedIndicatorColor = Theme.line,
                        cursorColor = Theme.text,
                    ),
                    modifier = Modifier.focusRequester(requester),
                )
            }
        },
        dismissButton = { DialogButton(t("Отмена"), onDismiss) },
        confirmButton = { DialogButton(confirmLabel, { onConfirm(value.text) }, enabled = ready) },
    )
}
