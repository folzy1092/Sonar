package com.folzy.sonar.features.update

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.update.UpdateRelease
import com.folzy.sonar.features.account.AuthPrimaryButton
import com.folzy.sonar.features.account.AuthSecondaryButton
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Всплывашка «Доступно обновление» над нижней панелью (`UpdatePopup.swift` iPhone): появляется, когда фоновая проверка нашла
// новую сборку; закрывается только нажатием — «Позже» (крестик), «Подробнее» или «Обновить». Позицию задаёт корень приложения.

private val PopupRadius = 22.dp
private val BadgeSide = 38.dp
private val CloseSide = 30.dp
private const val PREVIEW_LINES = 3

@Composable
fun UpdatePopup(
    release: UpdateRelease,
    onLater: () -> Unit,
    onDetails: () -> Unit,
    onUpdate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(PopupRadius)
    val later = t("Позже")
    val lines = release.whatsNew.flatMap { it.items }.take(PREVIEW_LINES)
    Column(
        modifier
            .fillMaxWidth()
            .shadow(24.dp, shape)
            .background(Theme.raisedHigh, shape)
            .border(BorderStroke(1.dp, Theme.line), shape)
            .padding(Sp.s3),
        verticalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
            Box(Modifier.size(BadgeSide).background(Theme.accent, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_arrow_down), contentDescription = null, tint = Theme.accentInk, modifier = Modifier.size(20.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(t("Доступно обновление"), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1)
                Text("Sonar ${release.label}", style = TypeScale.small.style(mono = true), color = Theme.textSecondary, maxLines = 1)
            }
            Box(
                Modifier
                    .size(CloseSide)
                    .background(Theme.line, CircleShape)
                    .pressable(scale = 0.9f, onClick = onLater)
                    .semantics { contentDescription = later },
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(16.dp))
            }
        }
        if (lines.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                lines.forEach { line ->
                    Text(
                        "• $line",
                        style = TypeScale.small.style(),
                        color = Theme.text.copy(alpha = 0.8f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            AuthSecondaryButton(t("Подробнее"), onClick = onDetails, modifier = Modifier.weight(1f))
            AuthPrimaryButton(t("Обновить"), onClick = onUpdate, modifier = Modifier.weight(1f))
        }
    }
}
